/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryView.instant;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryView.text;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.WorkbenchAction;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class WorkbenchTaskQueries {
    private final WorkbenchQueryReadPort db;
    private final WorkbenchPublicOutputReader output;
    private final WorkbenchTaskJson json;
    private final WorkbenchQueryCursor cursors;

    public WorkbenchTaskQueries(WorkbenchQueryReadPort db, WorkbenchPublicOutputReader output,
            WorkbenchTaskJson json, WorkbenchQueryCursor cursors) {
        this.db = db;
        this.output = output;
        this.json = json;
        this.cursors = cursors;
    }

    private Map<String, Object> key(UserContext u, String id) {
        if (u == null || u.tenantId() == null || u.tenantId().isBlank()
                || u.ownerUserId() == null || u.ownerUserId().isBlank()) {
            throw new WorkbenchTaskFault(401, "USER_IDENTITY_REQUIRED");
        }
        return args("tenant", u.tenantId(), "user", u.ownerUserId(), "taskId", id);
    }
    static void limit(int n) {
        if (n < 1 || n > 200) throw WorkbenchTaskJson.bad("limit");
    }
    private record Page(String binding, int size, String id, String column, String type) { }
    private record History(String taskId, String stepId, String cursor, int size) { }

    private void seek(Map<String, Object> p, Page page, String cursor) {
        limit(page.size);
        p.put("take", page.size + 1);
        var anchor = cursors.decode(page.binding, cursor);
        if (anchor != null) p.putAll(args("afterId", anchor.id(), "afterValue", WorkbenchQueryFilters.typed(page.type, anchor.value())));
    }
    private List<Map<String, Object>> trim(ObjectNode response, List<Map<String, Object>> rows, Page page) {
        if (rows.size() <= page.size) {
            response.putNull("nextCursor");
            return rows;
        }
        var last = rows.get(page.size - 1);
        Object v = last.get(page.column);
        String value = v == null ? null : "TIME".equals(page.type) ? instant(v).toString() : v.toString();
        response.put("nextCursor", cursors.encode(page.binding, new WorkbenchQueryCursor.Position((String)last.get(page.id), value)));
        return rows.subList(0, page.size);
    }
    public ObjectNode list(UserContext u, Map<String, String> filters, int n) {
        var p = key(u, null);
        limit(n);
        WorkbenchQueryFilters.apply(db, json, filters, p);
        var criteria = new TreeMap<String, String>(filters);
        criteria.remove("limit");
        criteria.remove("cursor");
        if (p.get("schemaVersion") != null) criteria.put("schemaVersion", (String)p.get("schemaVersion"));
        String binding = cursors.binding(u, "list", criteria);
        var page = new Page(binding, n, "task_id", "sort_value", (String)p.get("sortType"));
        seek(p, page, filters.get("cursor"));
        var result = json.object();
        var rows = trim(result, db.list(p), page);
        var items = result.putArray("items");
        if (rows.isEmpty()) return result;
        var view = new WorkbenchQueryView(json, Instant.now());
        var index = new HashMap<Object, ObjectNode>();
        for (var r : rows) {
            var item = view.summary(r);
            items.add(item);
            index.put(r.get("task_id"), item);
        }
        for (var r : db.progress(args("ids", index.keySet()))) {
            index.get(r.get("task_id")).putObject("progress").put("completed", ((Number)r.get("completed")).intValue())
                    .put("total", ((Number)r.get("total")).intValue());
        }
        return result;
    }
    public ObjectNode detail(UserContext u, String id, String include) {
        var p = key(u, id);
        var r = db.task(p);
        if (r == null) throw WorkbenchTaskJson.missing();
        if (include != null && !include.equals("taskProcess")) throw WorkbenchTaskJson.bad("include");
        var view = new WorkbenchQueryView(json, Instant.now());
        var t = view.detail(r);
        var people = t.putArray("participants");
        for (var m : db.members(p)) text(people.addObject(), m, "user_id", "id", "display_name", "name");
        var groups = t.putArray("groups");
        var steps = t.putArray("steps");
        var current = t.putArray("currentStepIds");
        var counted = new HashMap<Object, int[]>();
        var firstSteps = new HashMap<Object, String>();
        var waiting = new HashMap<String, ObjectNode>();
        int done = 0;
        for (var s : db.steps(p)) {
            var item = view.step(s);
            steps.add(item);
            if ("WAITING_HUMAN".equals(s.get("status"))) waiting.put((String)s.get("step_id"), item);
            if (Set.of("RUNNING", "WAITING_HUMAN", "FAILED").contains(s.get("status"))) current.add((String)s.get("step_id"));
            int completed = "COMPLETED".equals(s.get("status")) ? 1 : 0;
            done += completed;
            // The steps query orders each group by sort_order, step_id, just like the chat summary.
            firstSteps.putIfAbsent(s.get("group_id"), (String) s.get("step_id"));
            int[] progress = counted.computeIfAbsent(s.get("group_id"), ignored -> new int[2]);
            progress[0] += completed;
            progress[1]++;
        }
        WorkbenchWaitRounds.populate(id, waiting, db, json);
        if (!steps.isEmpty()) t.putObject("progress").put("completed", done).put("total", steps.size());
        for (var g : db.groups(p)) {
            var group = groups.addObject().put("sortOrder", ((Number)g.get("sort_order")).intValue());
            text(group, g, "group_id", "groupId", "title", "title", "summary", "summary");
            group.put("taskId", id).put("stepId", firstSteps.get(g.get("group_id")));
            group.set("taskTitle", t.get("title"));
            group.set("taskStatus", t.get("status"));
            group.set("responsibleAgent", t.get("responsibleAgent"));
            if (t.has("elapsedSeconds")) group.set("elapsedSeconds", t.get("elapsedSeconds"));
            int[] count = counted.get(g.get("group_id"));
            if (count != null) group.putObject("progress").put("completed", count[0]).put("total", count[1]);
        }
        t.set("allowedActions", json.tree(WorkbenchAction.allowed((String)r.get("status"), u.ownerUserId().equals(r.get("owner_id")))));
        if (include != null) t.set("taskProcess", history(u, new History(id, null, null, 50), p, r));
        return t;
    }

    public record StepProcessOptions(String cursor, int limit, String include, String confirmationCursor,
                                     Integer confirmationLimit) { }

    public ObjectNode process(UserContext u, String id, String step, String cursor, int n) {
        return stepProcess(u, id, step, new StepProcessOptions(cursor, n, null, null, null));
    }

    public ObjectNode stepProcess(UserContext u, String id, String step, StepProcessOptions options) {
        var p = key(u, id);
        Long head = db.feedHead(p);
        if (head == null) throw WorkbenchTaskJson.missing();
        Map<String, Object> r;
        if (step != null) {
            p.put("stepId", step);
            r = db.step(p);
        } else {
            r = db.task(p);
        }
        if (r == null) throw WorkbenchTaskJson.missing();
        boolean confirmations = "humanConfirmations".equals(options.include()) && step != null;
        if (!confirmations && (options.include() != null || options.confirmationCursor() != null
                || options.confirmationLimit() != null)) throw WorkbenchTaskJson.bad("include");
        var process = history(u, new History(id, step, options.cursor(), options.limit()), p, r);
        if (confirmations) {
            var cards = new WorkbenchConfirmationHistory(db, json, cursors);
            var key = key(u, id);
            key.put("stepId", step);
            key.put("feed", head);
            process.set("humanConfirmations", cards.read(u, key, process, options));
        }
        return process;
    }
    private ObjectNode history(UserContext u, History h, Map<String, Object> p, Map<String, Object> scope) {
        String step = h.stepId;
        String binding = cursors.binding(u, "process", args("task", h.taskId, "step", step));
        var page = new Page(binding, h.size, "operation_id", "started_at", "TIME");
        seek(p, page, h.cursor);
        var result = json.object().put("scope", step == null ? "TASK" : "STEP");
        if (step != null) {
            result.put("stepId", step).put("summary", (String)scope.get("summary"));
            if ("COMPLETED".equals(scope.get("status")) && scope.get("result_url") instanceof String url
                    && WorkbenchStepCards.trusted(url)) {
                result.put("resultUrl", url);
            }
            if (scope.get("execution_details_json") instanceof String details) {
                result.set("executionDetails", json.parse(details));
            }
            text(result, scope, "status", "status", "step_version", "stepVersion", "last_output_seq", "lastOutputSeq");
            if ("WAITING_HUMAN".equals(scope.get("status"))) {
                WorkbenchWaitRounds.populate(h.taskId, new HashMap<>(Map.of(step, result)), db, json);
            }
        } else text(result, scope, "last_task_output_seq", "lastOutputSeq");
        var ops = trim(result, db.operations(p), page);
        ArrayNode items = result.putArray("operations");
        if (ops.isEmpty()) return result;
        var parts = output.parts(u, h.taskId, step, ops.stream().map(r -> (String)r.get("operation_id")).toList());
        for (var r : ops) {
            var item = items.addObject();
            text(item, r, "operation_id", "operationId", "status", "status", "content", "content");
            item.put("startedAt", instant(r.get("started_at")).toString());
            if (r.get("finished_at") != null) item.put("finishedAt", instant(r.get("finished_at")).toString());
            item.set("parts", parts.getOrDefault(r.get("operation_id"), json.array()));
        }
        return result;
    }

    public ObjectNode logs(UserContext u, String id, String cursor, int n) {
        var p = key(u, id);
        if (db.feedHead(p) == null) throw WorkbenchTaskJson.missing();
        String binding = cursors.binding(u, "logs", Map.of("task", id));
        var page = new Page(binding, n, "audit_id", "creation_date", "TIME");
        seek(p, page, cursor);
        var result = json.object();
        var items = result.putArray("items");
        for (var r : trim(result, db.logs(p), page)) {
            var log = items.addObject();
            text(log, r, "audit_id", "auditId", "actor_type", "actorType", "actor_name", "actorName",
                    "object_type", "objectType", "object_id", "objectId", "action", "action", "outcome", "outcome");
            log.put("occurredAt", instant(r.get("creation_date")).toString());
        }
        return result;
    }

    private long authorizedHead(Map<String, Object> p, long after) {
        Long head = p.get("stepId") == null ? db.feedHead(p) : db.stepHead(p);
        if (head == null) throw WorkbenchTaskJson.missing();
        if (after < 0) throw WorkbenchTaskJson.bad("afterSeq");
        if (after > head) throw refresh();
        return head;
    }
    public void checkStart(UserContext u, String id, String step, long after) {
        var p = key(u, id);
        p.put("stepId", step);
        if (after < authorizedHead(p, after)) {
            p.put("next", after + 1);
            if (!db.retained(p)) throw refresh();
        }
    }
    public ObjectNode events(UserContext u, String id, String step, long after, int n) {
        var p = key(u, id);
        p.put("stepId", step);
        long head = authorizedHead(p, after);
        limit(n);
        long through = after + Math.min(head - after, n);
        var events = new TreeMap<Long, ObjectNode>();
        if (through > after) {
            p.putAll(args("after", after, "through", through));
            if (step == null) {
                var view = new WorkbenchQueryView(json, Instant.now());
                for (var r : db.stateRange(p)) events.put(((Number)r.get("feed_seq")).longValue(), view.state(r));
            }
            if (events.size() < through - after) {
                for (var e : output.range(u, id, step, after, through)) {
                    if (e.offset() <= after || e.offset() > through || events.putIfAbsent(e.offset(), e.event()) != null) throw refresh();
                }
            }
        }
        String topic = WorkbenchTaskSignals.topic(id, step);
        var result = json.object();
        var items = result.putArray("items");
        long last = after;
        for (var e : events.entrySet()) {
            if (e.getKey() != ++last) throw refresh();
            items.addObject().put("type", "task-event").put("topicId", topic).put("offset", Long.toString(last))
                    .putObject("details").set("event", e.getValue());
        }
        if (last != through) throw refresh();
        return result.put(step == null ? "nextAfterFeedSeq" : "nextAfterSeq", Long.toString(last)).put("hasMore", last < head);
    }
    private static WorkbenchTaskFault refresh() {
        return new WorkbenchTaskFault(410, "TASK_REFRESH_REQUIRED");
    }
}
