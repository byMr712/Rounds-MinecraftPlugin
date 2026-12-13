package com.rounds.telemetry;

import java.lang.reflect.Array;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tiny allocation-conscious JSON writer used by the telemetry pipeline.
 * It intentionally supports only the types the recorder emits: objects,
 * arrays/iterables, strings, numbers, booleans and null.
 */
public final class TelemetryJson {

    private TelemetryJson() {}

    public static Obj obj() {
        return new Obj();
    }

    public static final class Obj {
        private final LinkedHashMap<String, Object> values = new LinkedHashMap<>(16);

        public Obj put(String key, Object value) {
            if (key != null) values.put(key, value);
            return this;
        }

        public Obj putIf(boolean condition, String key, Object value) {
            if (condition) put(key, value);
            return this;
        }

        public Map<String, Object> values() {
            return values;
        }

        public String json() {
            StringBuilder sb = new StringBuilder(256);
            writeValue(sb, values);
            return sb.toString();
        }

        @Override
        public String toString() {
            return json();
        }
    }

    public static String json(Object value) {
        StringBuilder sb = new StringBuilder(128);
        writeValue(sb, value);
        return sb.toString();
    }

    private static void writeValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            writeString(sb, s);
        } else if (value instanceof Character ch) {
            writeString(sb, String.valueOf(ch));
        } else if (value instanceof Boolean b) {
            sb.append(b);
        } else if (value instanceof Number n) {
            writeNumber(sb, n);
        } else if (value instanceof Obj obj) {
            writeMap(sb, obj.values);
        } else if (value instanceof Map<?, ?> map) {
            writeMap(sb, map);
        } else if (value instanceof Iterable<?> iterable) {
            writeIterable(sb, iterable);
        } else if (value.getClass().isArray()) {
            sb.append('[');
            int len = Array.getLength(value);
            for (int i = 0; i < len; i++) {
                if (i > 0) sb.append(',');
                writeValue(sb, Array.get(value, i));
            }
            sb.append(']');
        } else {
            writeString(sb, String.valueOf(value));
        }
    }

    private static void writeMap(StringBuilder sb, Map<?, ?> map) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            writeString(sb, String.valueOf(e.getKey()));
            sb.append(':');
            writeValue(sb, e.getValue());
        }
        sb.append('}');
    }

    private static void writeIterable(StringBuilder sb, Iterable<?> iterable) {
        sb.append('[');
        boolean first = true;
        for (Object o : iterable) {
            if (!first) sb.append(',');
            first = false;
            writeValue(sb, o);
        }
        sb.append(']');
    }

    private static void writeNumber(StringBuilder sb, Number n) {
        if (n instanceof Double d) {
            if (Double.isNaN(d) || Double.isInfinite(d)) sb.append('0');
            else if (d == Math.rint(d) && Math.abs(d) < 1e12) sb.append((long) (double) d);
            else sb.append(d);
        } else if (n instanceof Float f) {
            if (Float.isNaN(f) || Float.isInfinite(f)) sb.append('0');
            else if (f == Math.rint(f) && Math.abs(f) < 1e12f) sb.append((long) (float) f);
            else sb.append(f);
        } else {
            sb.append(n);
        }
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
