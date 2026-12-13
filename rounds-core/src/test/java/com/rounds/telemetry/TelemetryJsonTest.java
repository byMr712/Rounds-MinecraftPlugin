package com.rounds.telemetry;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TelemetryJsonTest {

    @Test
    void writesNestedObjectsAndEscapesStrings() {
        String json = TelemetryJson.obj()
                .put("type", "state")
                .put("text", "line\n\"quoted\"")
                .put("nested", TelemetryJson.obj().put("ok", true).put("n", 3.5))
                .put("list", List.of(1, 2, 3))
                .put("map", Map.of("k", "v"))
                .json();
        assertTrue(json.contains("\"type\":\"state\""));
        assertTrue(json.contains("line\\n\\\"quoted\\\""));
        assertTrue(json.contains("\"nested\":{\"ok\":true,\"n\":3.5}"));
        assertTrue(json.contains("\"list\":[1,2,3]"));
        assertEquals('{', json.charAt(0));
        assertEquals('}', json.charAt(json.length() - 1));
    }
}
