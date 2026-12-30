package erm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "role", havingValue = "coordinator")
class Workflow {
    private static final Logger log = LoggerFactory.getLogger(Workflow.class);
    private final Cluster db;

    Workflow(Cluster db) { this.db = db; }

    private record Work(ObjectNode request, ObjectNode intent) {}

    // One candidate at a time. A competing claim removes the loser from
    // subsequent AVAILABLE queries. Never treat a failed shard read as empty.
    private static final String SEARCH = """
            WITH supply AS (
                SELECT id, (body#>>'{location,latitude}')::float8 AS lat,
                    (body#>>'{location,longitude}')::float8 AS lon
                FROM resources
                WHERE body->>'type'=? AND body->>'status'='AVAILABLE'
                    AND body->>'availability'='true' AND body->>'assignedRequestId' IS NULL
            ), distances AS (
                SELECT id, CASE WHEN lat=? AND abs(lat)=90 THEN 0 ELSE
                    12742000 * asin(sqrt(least(1,
                        power(sin(radians(lat-?)/2),2) +
                        cos(radians(lat))*cos(radians(?)) *
                        power(sin(radians((lon-?) - 360*round((lon-?)/360))/2),2)
                    ))) END AS metres
                FROM supply
            )
            SELECT id, metres FROM distances WHERE metres<=? ORDER BY metres,id LIMIT 1
            """;

    private Candidate nearest(ObjectNode request, int radius) {
        double lat = request.at("/location/latitude").asDouble();
        double lon = request.at("/location/longitude").asDouble();
        Candidate best = null;
        for (int i = 0; i < 3; i++) {
            List<Candidate> found = db.shard(i).query(SEARCH,
                    (rs, row) -> new Candidate(rs.getString(1), rs.getDouble(2)),
                    request.path("type").asText(), lat, lat, lat, lon, lon, radius);
            if (!found.isEmpty() && (best == null || found.getFirst().compareTo(best) < 0)) {
                best = found.getFirst();
            }
        }
        return best;
    }

    private Work lock(JdbcTemplate jdbc, String id) {
        return jdbc.query("select body,intent from requests where id=? for update",
                (rs, row) -> new Work(Util.json(rs.getString(1)),
                        rs.getString(2) == null ? null : Util.json(rs.getString(2))), id)
                .stream().findFirst().orElse(null);
    }

    private void save(JdbcTemplate jdbc, ObjectNode request, ObjectNode intent) {
        jdbc.update("update requests set body=?::jsonb,intent=?::jsonb,checked_at=now() where id=?",
                request.toString(), intent == null ? null : intent.toString(), request.path("id").asText());
    }

    private void state(ObjectNode request, String status, String phase, int radius) {
        request.put("status", status).putObject("matching").put("state", phase).put("radiusMeters", radius);
    }

    private boolean blocked(ObjectNode r) {
        String until = r.at("/matching/retryAfter").asText("");
        return r.at("/matching/state").asText().equals("PAUSED")
                || (!until.isEmpty() && Instant.parse(until).isAfter(Instant.now()));
    }

    // Record the retry before acknowledging the failed delivery. When the request
    // shard itself is down this transaction fails and the broker retains the job.
    void defer(Events.Job job) {
        db.tx(job.requestId(), jdbc -> {
            Work w = lock(jdbc, job.requestId());
            if (w == null || w.request.path("generation").asLong() != job.generation()
                    || !active(w.request) || blocked(w.request)) return null;
            var r = w.request;
            int attempt = r.at("/matching/attempts").asInt() + 1;
            int radius = r.at("/matching/radiusMeters").asInt();
            boolean pause = attempt >= 8;
            state(r, r.path("status").asText(), pause ? "PAUSED" : "RETRYING", radius);
            var progress = (ObjectNode) r.get("matching");
            progress.put("attempts", attempt).put("reason", "Processing could not be confirmed");
            if (!pause) progress.put("retryAfter", Instant.now().plusSeconds(Math.min(60, 1L << attempt)).toString());
            save(jdbc, r, w.intent);
            Events.enqueue(jdbc, r);
            return null;
        });
    }

    void process(String requestId, long generation) {
        for (int step = 0; step < 16; step++) {
            boolean done = db.tx(requestId, jdbc -> {
                Work work = lock(jdbc, requestId);
                if (work == null || work.request.path("generation").asLong() != generation) return true;
                ObjectNode request = work.request;
                if (blocked(request)) return true;
                int radius = request.at("/matching/radiusMeters").asInt();
                return switch (request.path("status").asText()) {
                    case "PENDING" -> plan(jdbc, request, radius);
                    case "ASSIGNING" -> reserve(jdbc, request, work.intent, radius);
                    default -> true;
                };
            });
            if (done) return;
        }
        // Yield under contention. The last durable state remains resumable.
        db.tx(requestId, jdbc -> {
            Work work = lock(jdbc, requestId);
            if (work != null && work.request.path("generation").asLong() == generation
                    && active(work.request)) Events.enqueue(jdbc, work.request);
            return null;
        });
    }

    private boolean plan(JdbcTemplate jdbc, ObjectNode request, int radius) {
        Candidate best = nearest(request, radius);
        if (best != null) {
            state(request, "ASSIGNING", "SEARCHING", radius);
            ObjectNode intent = request.objectNode().put("resourceId", best.resourceId())
                    .put("distanceMeters", best.distance()).put("generation", request.path("generation").asLong());
            save(jdbc, request, intent);
            return false;
        }
        var next = Candidate.nextRadius(radius);
        if (next.isPresent()) state(request, "PENDING", "SEARCHING", next.getAsInt());
        else state(request, "UNMATCHED", "EXHAUSTED", Candidate.MAX);
        save(jdbc, request, null);
        return next.isEmpty();
    }

    // The intent committed before this transaction. If the resource commits
    // but the request commit fails, replay checks the same owner and finishes.
    private boolean reserve(JdbcTemplate jdbc, ObjectNode request, ObjectNode intent, int radius) {
        if (intent == null || !request.path("generation").equals(intent.path("generation"))) {
            throw new IllegalStateException("Unconfirmed assignment identity");
        }
        String id = intent.path("resourceId").asText();
        ObjectNode resource = db.tx(id, owner -> {
            ObjectNode item = Util.json(owner.queryForObject(
                    "select body from resources where id=? for update", String.class, id));
            double distance = Util.distance(request.path("location"), item.path("location"));
            if (!item.path("type").equals(request.path("type")) || distance > Candidate.MAX ||
                    Math.abs(distance - intent.path("distanceMeters").asDouble()) > 0.000001) {
                throw new IllegalStateException("Resource no longer matches intent");
            }
            if ("ALLOCATED".equals(item.path("status").asText())) {
                return request.path("id").equals(item.path("assignedRequestId")) ? item : null;
            }
            if (!"AVAILABLE".equals(item.path("status").asText()) || !item.path("availability").asBoolean()
                    || item.hasNonNull("assignedRequestId")) return null;
            item.put("availability", false).put("status", "ALLOCATED")
                    .put("assignedRequestId", request.path("id").asText()).put("allocatedAt", Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString());
            owner.update("update resources set body=?::jsonb where id=?", item.toString(), id);
            return item;
        });
        if (resource == null) {
            state(request, "PENDING", "SEARCHING", radius);
            save(jdbc, request, null);
            return false;
        }
        state(request, "ASSIGNED", "ASSIGNED", radius);
        request.put("assignedResourceId", id).putObject("assignment").put("resourceId", id)
                .put("distanceMeters", intent.path("distanceMeters").asDouble()).set("location", resource.path("location"));
        save(jdbc, request, null);
        Events.notifyAssignment(jdbc, request);
        return true;
    }

    private boolean active(JsonNode request) {
        return switch (request.path("status").asText()) {
            case "PENDING", "ASSIGNING" -> true;
            default -> false;
        };
    }

    @Scheduled(fixedDelayString = "${erm.reconcile-ms:3000}")
    void reconcile() {
        for (int i = 0; i < 3; i++) {
            try {
                var ids = db.shard(i).queryForList("""
                        select id from requests where body->>'status' in ('UNMATCHED','PENDING','ASSIGNING')
                        and body#>>'{matching,state}' is distinct from 'PAUSED'
                        and checked_at < now() - case when body->>'status'='UNMATCHED'
                            then interval '2 seconds' else interval '30 seconds' end
                        order by checked_at,id limit 20
                        """, String.class);
                for (String id : ids) {
                    try {
                        db.tx(id, jdbc -> {
                            Work work = lock(jdbc, id);
                            if (work == null) return null;
                            var request = work.request;
                            if (blocked(request)) return null;
                            if ("UNMATCHED".equals(request.path("status").asText())) {
                                if (nearest(request, Candidate.MAX) == null) {
                                    jdbc.update("update requests set checked_at=now() where id=?", id);
                                    return null;
                                }
                                request.put("generation", request.path("generation").asLong() + 1);
                                state(request, "PENDING", "SEARCHING", 0);
                            }
                            if (active(request)) {
                                save(jdbc, request, work.intent);
                                Events.enqueue(jdbc, request);
                            }
                            return null;
                        });
                    } catch (RuntimeException e) {
                        log.warn("Request {} reconciliation deferred", id, e);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Shard {} reconciliation deferred", i, e);
            }
        }
    }
}
