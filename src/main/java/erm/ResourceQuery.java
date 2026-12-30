package erm;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

record ResourceQuery(String status, String type, String sort, int limit, String after) {
    static final Set<String> TYPES = Set.of("WATER", "FOOD", "MEDICINE", "TRANSPORTATION", "SHELTER");
    private static final String UNKNOWN = "0001-01-01T00:00:00Z";
    private static final int HISTORY = 50;

    ResourceQuery {
        if (!Set.of("", "UNALLOCATED", "AVAILABLE", "UNAVAILABLE", "ALLOCATED").contains(status)
                || !type.isEmpty() && !TYPES.contains(type)
                || !Set.of("", "allocated", "newest").contains(sort)
                || sort.equals("allocated") && !status.equals("ALLOCATED")
                || limit < 1 || limit > 100)
            throw new IllegalArgumentException("Invalid resource query");
        if (!after.isEmpty()) {
            if (sort.isEmpty()) Util.shard(after);
            else {
                String[] fields = after.split("/", -1);
                if (fields.length != 2) throw new IllegalArgumentException("Invalid cursor");
                Util.shard(fields[1]);
                try {
                    if (Instant.parse(fields[0]).getNano() % 1000 != 0)
                        throw new IllegalArgumentException("Invalid timestamp precision");
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("Invalid timestamp");
                }
            }
        }
    }

    List<ObjectNode> fetch(JdbcTemplate shard) {
        String sql = "select body::text from resources where true";
        var args = new ArrayList<Object>();
        if (!type.isEmpty()) {
            sql += " and body->>'type' = ?";
            args.add(type);
        }
        if (status.equals("UNALLOCATED")) {
            sql += " and body->>'status' in ('AVAILABLE','UNAVAILABLE')";
        } else if (!status.isEmpty()) {
            sql += " and body->>'status' = ?";
            args.add(status);
        }
        if (sort.isEmpty()) {
            sql += " and id > ? order by id";
            args.add(after);
        } else {
            String column = sort.equals("newest") ? "body->>'registeredAt'"
                    : "body->>'allocatedAt',body->>'allocationConfirmedAt'";
            String stamp = "coalesce(" + column + ",'" + UNKNOWN + "')::timestamptz";
            if (sort.equals("newest") && !after.isEmpty()) {
                sql += " and (" + stamp + ",id) < (?::timestamptz,?)";
                args.addAll(Arrays.asList(after.split("/")));
            }
            sql += " order by " + stamp + " desc, id desc";
        }
        args.add(sort.equals("allocated") ? HISTORY : limit + 1);
        return shard.query(sql + " limit ?", (rs, i) -> Util.json(rs.getString(1)), args.toArray());
    }

    private Instant time(ObjectNode row) {
        String stamp = sort.equals("newest") ? row.path("registeredAt").asText(UNKNOWN)
                : row.path("allocatedAt").asText(row.path("allocationConfirmedAt").asText(UNKNOWN));
        return Instant.parse(stamp);
    }

    private String cursor(ObjectNode row) {
        return (sort.isEmpty() ? "" : time(row) + "/") + row.path("id").asText();
    }

    Map<String,Object> merge(List<ObjectNode> rows) {
        Comparator<ObjectNode> byId = Comparator.comparing(row -> row.path("id").asText());
        var order = sort.isEmpty() ? byId : Comparator.comparing(this::time).thenComparing(byId).reversed();
        var sorted = rows.stream().sorted(order);
        // Allocation history always pages inside the current global top fifty.
        if (sort.equals("allocated")) {
            sorted = sorted.limit(HISTORY);
            if (!after.isEmpty()) {
                String[] fields = after.split("/");
                var boundary = Util.MAPPER.createObjectNode().put("allocatedAt", fields[0]).put("id", fields[1]);
                sorted = sorted.filter(row -> order.compare(row, boundary) > 0);
            }
        }
        return Views.page(sorted.limit(limit + 1).toList(), limit, "next", this::cursor);
    }
}
