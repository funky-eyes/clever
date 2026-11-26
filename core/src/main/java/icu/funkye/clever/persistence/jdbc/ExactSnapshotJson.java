package icu.funkye.clever.persistence.jdbc;

import tools.jackson.databind.JsonNode;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;

/** Exact, bounded comparison; unknown node types or oversized trees forbid generation reuse. */
final class ExactSnapshotJson {
    private record Pair(JsonNode left, JsonNode right, int depth) {}

    private ExactSnapshotJson() {}

    static boolean same(JsonNode left, JsonNode right) {
        if (left == null || right == null) return left == right;
        var pending = new ArrayDeque<Pair>();
        pending.add(new Pair(left, right, 0));
        int visited = 0;
        while (!pending.isEmpty()) {
            Pair pair = pending.removeLast();
            JsonNode a = pair.left(), b = pair.right();
            if (++visited > 20_000 || pair.depth() > 96 || a.getClass() != b.getClass()) return false;
            if (a.isObject()) {
                if (a.size() != b.size()) return false;
                if (a.size() > 20_000 - visited - pending.size()) return false;
                Iterator<Map.Entry<String, JsonNode>> ai = a.properties().iterator(),
                        bi = b.properties().iterator();
                while (ai.hasNext()) {
                    var ae = ai.next();
                    var be = bi.next();
                    if (!ae.getKey().equals(be.getKey())) return false;
                    pending.add(new Pair(ae.getValue(), be.getValue(), pair.depth() + 1));
                }
            } else if (a.isArray()) {
                if (a.size() != b.size()) return false;
                if (a.size() > 20_000 - visited - pending.size()) return false;
                for (int i = 0; i < a.size(); i++) pending.add(new Pair(a.get(i), b.get(i), pair.depth() + 1));
            } else if (a.isBigDecimal()) {
                if (!a.decimalValue().equals(b.decimalValue())) return false;
            } else if (a.isTextual() || a.isNumber() || a.isBoolean() || a.isNull()) {
                if (!a.equals(b)) return false;
            } else {
                return false;
            }
        }
        return true;
    }
}
