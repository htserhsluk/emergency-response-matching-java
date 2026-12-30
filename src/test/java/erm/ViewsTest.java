package erm;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ViewsTest {
    private ObjectNode row(int i) {
        return JsonNodeFactory.instance.objectNode().put("id", "%032x".formatted(i));
    }

    @Test void historyAppliesCursorAfterGlobalFiftyRowCap() {
        var rows = IntStream.rangeClosed(1, 53).mapToObj(i -> row(i).put("status", "ALLOCATED")).toList();
        var page = new ResourceQuery("ALLOCATED", "", "allocated", 48, "").merge(rows);
        var tail = new ResourceQuery("ALLOCATED", "", "allocated", 48, page.get("next").toString()).merge(rows);
        assertEquals(List.of(rows.get(4), rows.get(3)), tail.get("items"));
        assertFalse(tail.containsKey("next"));
    }

    @Test void historicalConfirmationAndUndatedRowsSortAfterNewerReservation() {
        var legacy = row(3).put("allocationConfirmedAt", "2026-01-01T00:00:00Z");
        var fresh = row(1).put("allocatedAt", "2026-01-01T00:00:00.001Z");
        var query = new ResourceQuery("ALLOCATED", "", "allocated", 20, "");
        assertEquals(List.of(fresh, legacy, row(2)), query.merge(List.of(legacy, row(2), fresh)).get("items"));
    }

    @Test void rejectsWrongSortStatusAndMalformedCursor() {
        assertThrows(IllegalArgumentException.class, () -> new ResourceQuery("", "", "allocated", 20, ""));
        assertThrows(IllegalArgumentException.class, () -> new ResourceQuery("", "", "newest", 20, "bad"));
        assertThrows(IllegalArgumentException.class, () -> new ResourceQuery("", "", "", 101, ""));
    }

    @Test void mapExcludesRequestDetailsAndPreservesLinks() {
        var request = row(1).put("details", "private").put("assignedResourceId", "owner");
        var point = Views.point("request", request);
        assertEquals(row(1).put("kind", "request").put("assignedResourceId", "owner"), point);
    }

    @Test void nearestFiveUseAscendingIdForTiesAndExcludeDistantRequests() {
        var rows = IntStream.rangeClosed(1, 6).mapToObj(i -> row(i).put("distanceMeters", 4_000_000)).toList();
        var choices = new java.util.ArrayList<>(rows.reversed());
        choices.add(row(0).put("distanceMeters", 4_000_001));
        assertEquals(rows.subList(0, 5), Views.nearest(choices));
        assertTrue(Views.nearest(choices.subList(6, 7)).isEmpty());
    }
}
