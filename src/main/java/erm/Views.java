package erm;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.util.function.Function;

@RestController
@ConditionalOnProperty(name="role", havingValue="coordinator")
class Views {
    private final Cluster db;
    Views(Cluster db) { this.db = db; }

    static Map<String,Object> page(List<ObjectNode> items, int limit, String name, Function<ObjectNode,String> cursor) {
        if (items.size() <= limit) return Map.of("items", items);
        return Map.of("items", items.subList(0, limit), name, cursor.apply(items.get(limit - 1)));
    }

    @GetMapping("/resources")
    Map<String,Object> resources(@RequestParam(defaultValue="") String status,
                                 @RequestParam(defaultValue="") String type,
                                 @RequestParam(defaultValue="") String sort,
                                 @RequestParam(defaultValue="20") int limit,
                                 @RequestParam(defaultValue="") String after) {
        var query = new ResourceQuery(status, type, sort, limit, after);
        var rows = new ArrayList<ObjectNode>();
        for (int i = 0; i < 3; i++) rows.addAll(query.fetch(db.shard(i)));
        return query.merge(rows);
    }

    static ObjectNode point(String kind, ObjectNode row) {
        return row.retain("id", "type", "location", "status", "assignedRequestId", "assignedResourceId")
                .put("kind", kind);
    }

    private static String mapCursor(ObjectNode row) {
        return row.path("kind").asText() + ":" + row.path("id").asText();
    }

    @GetMapping("/map/locations")
    Map<String,Object> locations(@RequestParam String type, @RequestParam(defaultValue="") String after) {
        if (!type.equals("ALL") && !ResourceQuery.TYPES.contains(type))
            throw new IllegalArgumentException("Invalid map type");
        if (!after.isEmpty() && !after.matches("(request|resource):[0-9a-f]{32}"))
            throw new IllegalArgumentException("Invalid map cursor");
        var rows = new ArrayList<ObjectNode>();
        for (String kind : List.of("request", "resource")) {
            if (kind.equals("request") && after.startsWith("resource:")) continue;
            String from = after.startsWith(kind + ":") ? after.substring(kind.length() + 1) : "";
            String sql = "select body::text from " + kind + "s where id > ? "
                    + "and (? = 'ALL' or body->>'type' = ?) order by id limit 101";
            for (int i = 0; i < 3; i++)
                rows.addAll(db.shard(i).query(sql, (rs, n) -> point(kind, Util.json(rs.getString(1))), from, type, type));
            if (rows.size() > 100) break;
        }
        rows.sort(Comparator.comparing(Views::mapCursor));
        return page(rows, 100, "next", Views::mapCursor);
    }

    private static ObjectNode one(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.query(sql, (rs, n) -> Util.json(rs.getString(1)), args).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    static List<ObjectNode> nearest(List<ObjectNode> rows) {
        return rows.stream().filter(row -> row.path("distanceMeters").asDouble() <= Candidate.MAX)
                .sorted(Comparator.comparingDouble((ObjectNode row) -> row.path("distanceMeters").asDouble())
                        .thenComparing(row -> row.path("id").asText())).limit(5).toList();
    }

    @GetMapping("/resources/{id}/candidates")
    Map<String,Object> candidates(@PathVariable String id) {
        var resource = one(db.forId(id), "select body::text from resources where id=?", id);
        String owner = resource.path("assignedRequestId").asText("");
        if (!owner.isEmpty()) {
            var request = one(db.forId(owner), "select body::text from requests where id=?", owner);
            var assignment = request.path("assignment");
            if (Set.of("ASSIGNED", "COMPLETED").contains(request.path("status").asText())
                    && id.equals(request.path("assignedResourceId").asText())
                    && id.equals(assignment.path("resourceId").asText())) {
                request.retain("id", "location").set("distanceMeters", assignment.get("distanceMeters"));
                return Map.of("items", List.of(), "assignedRequest", request);
            }
            return Map.of("items", List.of());
        }
        var rows = new ArrayList<ObjectNode>();
        for (int i = 0; i < 3; i++) {
            rows.addAll(db.shard(i).query("""
                    select body::text from requests where body->>'type' = ?
                    and body->>'status' in ('PENDING','UNMATCHED','ASSIGNING') and intent is null
                    and body #>> '{matching,state}' is distinct from 'PAUSED'
                    and body->>'assignedResourceId' is null
                    """, (rs, n) -> {
                var row = Util.json(rs.getString(1)).retain("id", "location");
                return row.put("distanceMeters", Util.distance(row.get("location"), resource.get("location")));
            }, resource.path("type").asText()));
        }
        return Map.of("items", nearest(rows));
    }

    @GetMapping("/requests/{id}/notifications")
    Map<String,Object> notifications(@PathVariable String id, @RequestParam(defaultValue="") String after,
                                     @RequestParam(defaultValue="20") int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid inbox limit");
        if (!after.isEmpty()) Util.shard(after);
        var jdbc = db.forId(id);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from requests where id=?)", Boolean.class, id)))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var rows = jdbc.query("""
                select body::text from notifications where body->>'requestId'=? and id>? order by id limit ?
                """, (rs, n) -> Util.json(rs.getString(1)), id, after, limit + 1);
        return page(rows, limit, "nextAfter", row -> row.path("id").asText());
    }

    @PutMapping("/requests/{id}/notifications/{notificationId}/read")
    ObjectNode read(@PathVariable String id, @PathVariable String notificationId,
                    @RequestHeader("Idempotency-Key") String key, @RequestBody String body) {
        Util.key(key);
        Util.shard(notificationId);
        if (!Util.json(body).isEmpty()) throw new IllegalArgumentException("Expected an empty object");
        // Only one legal payload. The row retains the first read timestamp across all keys and retries.
        return db.tx(id, jdbc -> one(jdbc, """
                update notifications set body = case when body->>'readAt' is null
                    then jsonb_set(body, '{readAt}', to_jsonb(clock_timestamp())) else body end
                where id=? and body->>'requestId'=? and exists(select 1 from requests where id=?)
                returning body::text
                """, notificationId, id, id));
    }
}
