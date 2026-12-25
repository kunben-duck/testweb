/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;

@Component
public class WorkbenchTaskExtensions {
    private final WorkbenchTaskRepository repository;
    private final WorkbenchTaskJson json;
    private final WorkbenchProperties properties;

    public WorkbenchTaskExtensions(WorkbenchTaskRepository repository, WorkbenchTaskJson json, WorkbenchProperties properties) {
        this.repository = repository;
        this.json = json;
        this.properties = properties;
    }

    // null 表示没有字典。已发布的空字典仍须校验字段，不能作为无字典处理。
    ObjectNode dictionary(Map<String, Object> task, JsonNode values) {
        var schema = repository.schema(task);
        if (schema == null) {
            boolean allowUnbound = properties.isRelaxedWorkflowValidation() && task.get("schema_version") == null;
            if (!allowUnbound && values != null && !values.isEmpty()) throw WorkbenchTaskJson.bad("SCHEMA_REQUIRED");
            return null;
        }
        task.put("schema_version", schema.get("schema_version"));
        return json.read((String) schema.get("definition_json"));
    }

    void update(Map<String, Object> task, JsonNode values) {
        if (values.isEmpty()) {
            repository.clearValues(task);
            return;
        }
        boolean needsVersion = task.get("schema_version") == null;
        ObjectNode fields = dictionary(task, values);
        if (fields != null && needsVersion && repository.pinTaskSchema(task) != 1) {
            throw new IllegalStateException("Could not pin the dictionary for the locked task");
        }
        replace(task, fields, values);
    }

    void replace(Map<String, Object> task, ObjectNode fields, JsonNode values) {
        if (!values.isObject() || values.size() > 64) {
            throw WorkbenchTaskJson.bad("extensions");
        }
        // patchTask 已保留 extensions_json，只有绑定字典的任务才写类型索引。
        if (fields == null) return;
        repository.clearValues(task);
        values.fields().forEachRemaining(entry -> {
            var def = fields.path(entry.getKey());
            if (!def.isObject()) {
                throw WorkbenchTaskJson.bad("UNREGISTERED_FIELD");
            }
            if (entry.getValue().isNull()) {
                return;
            }
            var row = typed(entry.getValue(), def.path("type").asText().toUpperCase(Locale.ROOT));
            row.putAll(args("tenant_id", task.get("tenant_id"), "task_id", task.get("task_id"), "app_id",
                    task.get("app_id"), "schema_version", task.get("schema_version"), "field_key", entry.getKey(),
                    "creation_date", task.get("last_update_date"), "last_update_date", task.get("last_update_date")));
            repository.indexValue(row);
        });
    }

    private Map<String, Object> typed(JsonNode value, String type) {
        return switch (type) {
            case "TEXT" -> {
                if (!value.isTextual() || value.textValue().codePointCount(0, value.textValue().length()) > 300) {
                    throw WorkbenchTaskJson.bad("extensionText");
                }
                yield args("text_value", value.textValue());
            }
            case "NUMBER" -> {
                if (!value.isNumber()) {
                    throw WorkbenchTaskJson.bad("extensionNumber");
                }
                yield args("number_value", value.decimalValue());
            }
            case "BOOLEAN" -> {
                if (!value.isBoolean()) {
                    throw WorkbenchTaskJson.bad("extensionBoolean");
                }
                yield args("bool_value", value.booleanValue());
            }
            case "TIME" -> {
                try {
                    yield args("time_value", Instant.parse(value.asText()));
                } catch (DateTimeException ex) {
                    throw WorkbenchTaskJson.bad("extensionTime");
                }
            }
            default -> throw WorkbenchTaskJson.bad("extensionType");
        };
    }
}
