package com.pinsure.applet;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Plain-text rendering of server data for read-only detail panes, and request body helpers. */
public final class Detail {
    private Detail() {
    }

    /** Builds a request body from alternating names and values; null values are left out. */
    public static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i + 1] != null) {
                m.put(String.valueOf(kv[i]), kv[i + 1]);
            }
        }
        return m;
    }

    /** Renders a data map as indented "name: value" lines. Nested maps and lists are included in full. */
    public static String render(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();
        if (data != null) {
            renderMap(sb, data, 0);
        }
        return sb.toString();
    }

    private static void renderMap(StringBuilder sb, Map<?, ?> m, int indent) {
        String pad = pad(indent);
        for (Map.Entry<?, ?> e : m.entrySet()) {
            Object v = e.getValue();
            String name = String.valueOf(e.getKey());
            if (v instanceof Map) {
                sb.append(pad).append(name).append(":\n");
                renderMap(sb, (Map<?, ?>) v, indent + 2);
            } else if (v instanceof List) {
                List<?> list = (List<?>) v;
                sb.append(pad).append(name).append(": ").append(list.size()).append(list.size() == 1 ? " item" : " items")
                        .append('\n');
                renderList(sb, list, indent + 2);
            } else {
                sb.append(pad).append(name).append(": ").append(Ui.text(v)).append('\n');
            }
        }
    }

    private static void renderList(StringBuilder sb, List<?> list, int indent) {
        String pad = pad(indent);
        int n = 1;
        for (Object item : list) {
            if (item instanceof Map) {
                sb.append(pad).append('[').append(n++).append("]\n");
                renderMap(sb, (Map<?, ?>) item, indent + 2);
            } else {
                sb.append(pad).append(Ui.text(item)).append('\n');
            }
        }
    }

    /** Values from a list of maps as one line each, for quick reading of short lists. */
    public static List<String> lines(List<Map<String, Object>> rows, String... keys) {
        List<String> out = new ArrayList<String>();
        for (Map<String, Object> r : rows) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < keys.length; i++) {
                if (i > 0) {
                    sb.append("  ");
                }
                sb.append(Ui.text(r.get(keys[i])));
            }
            out.add(sb.toString());
        }
        return out;
    }

    private static String pad(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(' ');
        }
        return sb.toString();
    }
}
