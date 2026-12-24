package com.wxplatform.knowledge;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按业务编号逐列比较两版表格。行移动不算变化；编号重复或缺失时拒绝自动判断。 */
final class VersionDiff {

    private static final int MAX_CHANGES = 500;

    private VersionDiff() {
    }

    /** @param rows 每行的 location 和 dataJson */
    static Map<String, Object> compare(Db db, List<Map<String, Object>> before, List<Map<String, Object>> after,
                                       String keyColumn) {
        List<Map<String, JsonNode>> oldRows = read(db, before);
        List<Map<String, JsonNode>> newRows = read(db, after);
        if (oldRows.isEmpty() || newRows.isEmpty()) {
            throw ApiException.badRequest("只有解析成功的表格可以比较");
        }
        Set<String> oldColumns = columns(oldRows);
        Set<String> newColumns = columns(newRows);
        Set<String> shared = new LinkedHashSet<>(oldColumns);
        shared.retainAll(newColumns);
        String key = keyColumn != null ? keyColumn : shared.stream()
                .filter(name -> DocumentParser.KEY_HEADER.matcher(name).matches()).findFirst().orElse(null);
        if (key == null || !shared.contains(key)) {
            throw ApiException.badRequest("无法确定业务编号列，请从共有的列中选择：" + String.join("、", shared));
        }
        List<String> problems = new ArrayList<>();
        Map<String, Map<String, JsonNode>> oldByKey = index(oldRows, key, "旧版", problems);
        Map<String, Map<String, JsonNode>> newByKey = index(newRows, key, "新版", problems);

        List<Map<String, Object>> changes = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Map<String, JsonNode>> entry : newByKey.entrySet()) {
            Map<String, JsonNode> old = oldByKey.get(entry.getKey());
            if (old == null) {
                total += add(changes, Db.map("type", "ADDED", "key", entry.getKey(), "column", null,
                        "after", cell(entry.getValue().get(key))));
                continue;
            }
            for (String column : shared) {
                JsonNode a = old.get(column);
                JsonNode b = entry.getValue().get(column);
                boolean value = !text(a, "value").equals(text(b, "value"));
                if (value || !text(a, "formula").equals(text(b, "formula"))) {
                    total += add(changes, Db.map("type", value ? "CHANGED" : "FORMULA", "key", entry.getKey(),
                            "column", column, "before", cell(a), "after", cell(b)));
                }
            }
        }
        for (Map.Entry<String, Map<String, JsonNode>> entry : oldByKey.entrySet()) {
            if (!newByKey.containsKey(entry.getKey())) {
                total += add(changes, Db.map("type", "REMOVED", "key", entry.getKey(), "column", null,
                        "before", cell(entry.getValue().get(key))));
            }
        }
        Set<String> addedColumns = new LinkedHashSet<>(newColumns);
        addedColumns.removeAll(oldColumns);
        Set<String> removedColumns = new LinkedHashSet<>(oldColumns);
        removedColumns.removeAll(newColumns);
        return Db.map("keyColumn", key, "columns", shared, "addedColumns", addedColumns,
                "removedColumns", removedColumns, "total", total, "changes", changes, "problems", problems);
    }

    private static int add(List<Map<String, Object>> changes, Map<String, Object> change) {
        if (changes.size() < MAX_CHANGES) {
            changes.add(change);
        }
        return 1;
    }

    private static List<Map<String, JsonNode>> read(Db db, List<Map<String, Object>> rows) {
        List<Map<String, JsonNode>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (row.get("dataJson") != null) {
                Map<String, JsonNode> columns = new LinkedHashMap<>();
                db.parse(row.get("dataJson")).forEach(cell -> columns.putIfAbsent(cell.path("name").asString(), cell));
                result.add(columns);
            }
        }
        return result;
    }

    private static Set<String> columns(List<Map<String, JsonNode>> rows) {
        Set<String> names = new LinkedHashSet<>();
        rows.forEach(row -> names.addAll(row.keySet()));
        return names;
    }

    private static Map<String, Map<String, JsonNode>> index(List<Map<String, JsonNode>> rows, String key, String label,
                                                            List<String> problems) {
        Map<String, Map<String, JsonNode>> result = new LinkedHashMap<>();
        Set<String> repeated = new LinkedHashSet<>();
        int missing = 0;
        for (Map<String, JsonNode> row : rows) {
            String value = text(row.get(key), "value");
            if (value.isEmpty()) {
                missing++;
            } else if (result.putIfAbsent(value, row) != null) {
                repeated.add(value);
            }
        }
        if (!repeated.isEmpty()) {
            throw ApiException.badRequest(label + "中编号重复，无法自动比较：" + String.join("、",
                    repeated.stream().limit(10).toList()));
        }
        if (missing > 0) {
            problems.add(label + "有 " + missing + " 行没有编号，没有参与比较");
        }
        return result;
    }

    private static String text(JsonNode cell, String field) {
        return cell == null ? "" : cell.path(field).asString("").trim();
    }

    private static Map<String, Object> cell(JsonNode cell) {
        return cell == null ? null : Db.map("address", text(cell, "address"), "value", text(cell, "value"),
                "formula", cell.path("formula").asString(null));
    }
}
