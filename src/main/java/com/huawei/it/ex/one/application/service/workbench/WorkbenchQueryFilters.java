/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.bad;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import java.sql.Timestamp;

final class WorkbenchQueryFilters {
    private static final Set<String> KEYS = Set.of("relation", "appId", "status", "schemaVersion",
            "field", "op", "value", "sort", "direction", "cursor", "limit");
    private static final Set<String> STATUS = Set.of("PENDING", "RUNNING", "WAITING_HUMAN", "PAUSED",
            "COMPLETED", "FAILED", "TERMINATED");
    private record Field(String op, String key, String value) { }
    private WorkbenchQueryFilters() { }

    static void apply(WorkbenchQueryReadPort db, WorkbenchTaskJson json, Map<String, String> query, Map<String, Object> p) {
        String relation = query.getOrDefault("relation", "ALL");
        if (!Set.of("ALL", "OWNER", "PARTICIPANT").contains(relation)) throw bad("relation");
        String status = query.get("status");
        if (status != null && !STATUS.contains(status)) throw bad("status");
        List<Field> fields = fields(query);
        var conditions = new ArrayList<Map<String, Object>>();
        p.putAll(args("relation", relation, "status", status, "app", query.get("appId"),
                "conditions", conditions, "desc", true, "sortType", "TIME"));
        for (String key : List.of("appId", "schemaVersion")) {
            if (query.containsKey(key) && (query.get(key).isBlank() || query.get(key).length() > 128)) throw bad(key);
        }
        if (fields.isEmpty()) {
            if (query.containsKey("direction") || query.containsKey("schemaVersion")) throw bad("query");
            return;
        }
        if (p.get("app") == null) throw bad("appId");
        p.put("schemaVersion", query.get("schemaVersion"));
        var schema = db.schema(p);
        if (schema == null) throw bad("schemaVersion");
        p.put("schemaVersion", schema.get("schema_version"));
        JsonNode definition = json.read((String) schema.get("definition_json"));
        for (Field field : fields) {
            JsonNode def = definition.path(field.key);
            if (field.key.isBlank() || !def.path(field.op).isBoolean() || !def.path(field.op).booleanValue()) {
                throw bad("extensionField");
            }
            String type = def.path("type").asText().toUpperCase(Locale.ROOT);
            if (!Set.of("TEXT", "NUMBER", "BOOLEAN", "TIME").contains(type)) throw bad("extensionType");
            if ("sort".equals(field.op)) {
                String direction = query.getOrDefault("direction", "asc");
                if (p.containsKey("sortKey") || !Set.of("asc", "desc").contains(direction) || field.value != null) throw bad("sort");
                p.putAll(args("sortKey", field.key, "sortType", type, "desc", "desc".equals(direction)));
                continue;
            }
            boolean search = "search".equals(field.op);
            if (field.value == null || field.value.length() > 300) throw bad("value");
            if (search && (!"TEXT".equals(type) || field.value.isBlank())) throw bad("search");
            Object value = search ? "%" + field.value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"
                    : typed(type, field.value);
            conditions.add(args("key", field.key, "search", search, "type", type, "value", value));
        }
        if (query.containsKey("direction") && !p.containsKey("sortKey")) throw bad("direction");
    }

    private static List<Field> fields(Map<String, String> query) {
        List<Field> fields = new ArrayList<>();
        query.forEach((key, value) -> {
            if (key.startsWith("filter.") || key.startsWith("search.")) {
                int dot = key.indexOf('.');
                fields.add(new Field(key.substring(0, dot), key.substring(dot + 1), value));
            } else if (!KEYS.contains(key)) throw bad("query");
        });
        if (query.containsKey("sort")) fields.add(new Field("sort", query.get("sort"), null));
        if (query.containsKey("field")) {
            String op = query.getOrDefault("op", "filter");
            if (!Set.of("filter", "sort", "search").contains(op)) throw bad("op");
            fields.add(new Field(op, query.get("field"), query.get("value")));
        } else if (query.containsKey("op") || query.containsKey("value")) throw bad("field");
        if (fields.size() > 16) throw bad("fields");
        return fields;
    }

    static Object typed(String type, String value) {
        if (value == null) return null;
        try {
            return switch (type) {
                case "TEXT" -> value;
                case "NUMBER" -> {
                    var n = new BigDecimal(value);
                    if (Math.abs((long) n.scale()) > 16383 || n.precision() > 300) throw bad("number");
                    yield n;
                }
                case "TIME" -> Timestamp.from(Instant.parse(value));
                case "BOOLEAN" -> {
                    if (!value.equals("true") && !value.equals("false")) throw bad("boolean");
                    yield Boolean.valueOf(value);
                }
                default -> throw bad("extensionType");
            };
        } catch (IllegalArgumentException | DateTimeException ex) {
            throw bad("value");
        }
    }
}
