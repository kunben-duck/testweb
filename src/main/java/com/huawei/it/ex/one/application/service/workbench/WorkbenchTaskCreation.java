/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

@Service
public class WorkbenchTaskCreation {
    public record Result(boolean created, ObjectNode response) {
    }

    private record ChatSource(String sessionId, ObjectNode signedClaims) {
    }

    private static final String TASK_CREATED = "task.created";
    static final Set<String> FIELDS = Set.of("requestId", "title", "description", "locale", "channel", "owner", "appId",
            "appName", "tags", "participants", "creator", "responsibleAgent", "executingAgents", "collaboratingAgents",
            "recommendedSkills", "agentExecutionStatus", "taskContext", "extensions", "plannedStart", "plannedEnd",
            "businessCode", "status", "progressSummary", "statusDescription", "sessionId", "taskCreationContext", "tenantId");
    private final WorkbenchTaskRepository store;
    private final WorkbenchTaskAccess access;
    private final WorkbenchTaskExtensions extensions;
    private final WorkbenchTaskLedger ledger;
    private final WorkbenchTaskJson json;
    private final UserNotificationPublisher notifications;

    public WorkbenchTaskCreation(WorkbenchTaskRepository store, WorkbenchTaskAccess access,
            WorkbenchTaskExtensions extensions, WorkbenchTaskLedger ledger, WorkbenchTaskJson json,
            UserNotificationPublisher notifications) {
        this.store = store;
        this.access = access;
        this.extensions = extensions;
        this.ledger = ledger;
        this.json = json;
        this.notifications = notifications;
    }

    @Transactional
    public Result create(ObjectNode body) {
        if (!access.enabled()) throw WorkbenchTaskJson.missing();
        WorkbenchTaskJson.only(body, FIELDS);
        var task = build(body);
        if (body.has("participants")) {
            WorkbenchSnapshotFields.names(body, "participants");
        }
        ChatSource source = chatSource(body, task);
        task.put("tenant_id", resolveTenant(body, source, task));
        String hash = fingerprint(body, source);
        var prior = store.creationReceipt(task);
        if (prior != null) {
            return replay(prior, hash, source);
        }
        if (source != null) {
            var link = link(task, source);
            // Direct callers already locked the session to obtain the tenant.
            if (source.signedClaims() != null) {
                requireSourceSession(link);
                prior = store.creationReceipt(task);
                if (prior != null) return replay(prior, hash, source);
            }
            if (store.sessionTask(link) != null) {
                throw WorkbenchTaskJson.conflict("SESSION_ALREADY_LINKED");
            }
        }
        ObjectNode dictionary = extensions.dictionary(task, body.get("extensions"));
        if (store.insertTask(task) == 0) {
            prior = store.creationReceipt(task);
            if (prior == null) {
                throw WorkbenchTaskJson.conflict("CREATE_KEY_CONFLICT");
            }
            return replay(prior, hash, source);
        }
        if (body.has("participants")) {
            ledger.replaceMembers(task, body.get("participants"));
        }
        if (body.has("extensions")) {
            extensions.replace(task, dictionary, body.get("extensions"));
        }
        if (source != null) {
            store.insertSource(link(task, source));
        }
        var result = finish(task, hash, source);
        notifyCreated(task, body.path("participants"), source);
        return result;
    }

    private void notifyCreated(Map<String, Object> task, JsonNode participants, ChatSource source) {
        String ownerId = (String) task.get("owner_id");
        var recipients = new LinkedHashSet<String>();
        recipients.add(ownerId);
        for (var participant : participants) {
            recipients.add(participant.path("id").textValue());
        }
        String tenantId = (String) task.get("tenant_id");
        String taskId = (String) task.get("task_id");
        var taskNotification = new UserNotification(TASK_CREATED, Map.of("taskId", taskId));
        for (String userId : recipients) {
            // The SOURCE session is private to the chat user who created the task.
            var notification = source != null && userId.equals(ownerId)
                    ? new UserNotification(TASK_CREATED, Map.of("taskId", taskId, "sessionId", source.sessionId()))
                    : taskNotification;
            notifications.publish(new UserNotificationRecipient(tenantId, userId), notification);
        }
    }

    private String resolveTenant(ObjectNode body, ChatSource source, Map<String, Object> task) {
        String supplied = body.path("tenantId").textValue();
        if (body.has("tenantId") && !WorkbenchTaskAccess.validTenant(supplied)) {
            throw WorkbenchTaskJson.bad("TENANT_ID");
        }
        if (source != null) {
            String tenant = resolveChatIdentity(task, source);
            if (supplied != null && !supplied.equals(tenant)) throw WorkbenchTaskJson.denied();
            return tenant;
        }
        if (supplied != null) return supplied;
        var tenants = store.tenantIdsForApp((String) task.get("app_id"));
        if (tenants.isEmpty()) throw WorkbenchTaskJson.bad("TENANT_ID");
        if (tenants.size() > 1) throw WorkbenchTaskJson.conflict("APP_TENANT_AMBIGUOUS");
        return tenants.getFirst();
    }

    private Map<String, Object> requireSourceSession(Map<String, Object> link) {
        var session = store.lockSourceSession(link);
        if (session == null) throw WorkbenchTaskJson.missing();
        return session;
    }

    private String resolveChatIdentity(Map<String, Object> task, ChatSource source) {
        String tenant;
        String user;
        if (source.signedClaims() == null) {
            var session = requireSourceSession(link(task, source));
            tenant = (String) session.get("tenant_id");
            user = (String) session.get("user_id");
        } else {
            tenant = source.signedClaims().required("tenant").textValue();
            user = source.signedClaims().required("user").textValue();
        }
        task.put("owner_id", user);
        task.put("creator_id", user);
        task.put("creator_type", "USER");
        task.putIfAbsent("owner_name", task.getOrDefault("creator_name", user));
        task.putIfAbsent("creator_name", task.get("owner_name"));
        return tenant;
    }

    private Map<String, Object> build(ObjectNode body) {
        String channel = WorkbenchTaskJson.text(body, "channel", 32);
        String locale = WorkbenchTaskJson.text(body, "locale", 32);
        if (!Set.of("AGENT", "CHAT", "SCHEDULED", "EXTERNAL").contains(channel)) {
            throw WorkbenchTaskJson.bad("channel");
        }
        if (!Set.of("zh", "en").contains(locale)) {
            throw WorkbenchTaskJson.bad("locale");
        }
        var now = Instant.now();
        var row = args("task_id", WorkbenchTaskJson.newId("task"), "channel", channel, "locale",
                locale, "app_id", WorkbenchTaskJson.id(body, "appId"), "app_name",
                WorkbenchTaskJson.text(body, "appName", 256), "create_request_id",
                WorkbenchTaskJson.id(body, "requestId"), "task_version", 1L, "assignment_version", 1L, "last_feed_seq",
                1L, "last_task_output_seq", 0L, "creation_date", now, "last_update_date", now, "tags_json", "[]",
                "skills_json", "[]", "collaborators_json", "[]", "extensions_json", "{}");
        WorkbenchTaskJson.text(body, "title", 300);
        WorkbenchTaskJson.text(body, "agentExecutionStatus", 128);
        WorkbenchTaskJson.text(body, "status", 32);
        boolean chat = "CHAT".equals(channel);
        if (!chat && !body.has("owner")) throw WorkbenchTaskJson.bad("owner");
        WorkbenchTaskJson.items(body, "executingAgents", 128);
        WorkbenchSnapshotFields.patchTask(row, body);
        WorkbenchSnapshotFields.transition(row, body, false, now, false);
        WorkbenchSnapshotFields.identity(row, body.path("responsibleAgent"), "responsible_agent");
        if (!chat || body.has("creator")) {
            JsonNode creator = body.path("creator");
            WorkbenchTaskJson.only(creator, Set.of("type", "id", "name"));
            row.put("creator_type", WorkbenchTaskJson.text(creator, "type", 32));
            row.put("creator_id", WorkbenchTaskJson.id(creator, "id"));
            row.put("creator_name", WorkbenchTaskJson.text(creator, "name", 256));
        }
        return row;
    }

    private ChatSource chatSource(ObjectNode body, Map<String, Object> task) {
        if ("PRODUCT".equals(task.get("creator_type"))) {
            if (!task.get("app_id").equals(task.get("creator_id"))) throw WorkbenchTaskJson.denied();
        } else if (body.has("creator") && !"USER".equals(task.get("creator_type"))) {
            throw WorkbenchTaskJson.bad("creator");
        }
        if (!"CHAT".equals(task.get("channel"))) {
            if (body.has("sessionId")) throw WorkbenchTaskJson.bad("sessionId");
            if (body.has("taskCreationContext")) {
                throw WorkbenchTaskJson.bad("taskCreationContext");
            }
            return null;
        }
        Object expectedUser = task.getOrDefault("owner_id", task.get("creator_id"));
        if (body.has("creator") && (!"USER".equals(task.get("creator_type"))
                || !task.get("creator_id").equals(expectedUser))) {
            throw WorkbenchTaskJson.denied();
        }
        if (body.has("sessionId") || !body.has("taskCreationContext")) {
            return new ChatSource(WorkbenchTaskJson.id(body, "sessionId"), null);
        }
        var claims = access.verify(WorkbenchTaskJson.text(body, "taskCreationContext", 4096), (String) task.get("app_id"),
                (String) task.get("responsible_agent_id"), (String) expectedUser);
        return new ChatSource(claims.get("session").textValue(), claims);
    }

    private String fingerprint(ObjectNode body, ChatSource source) {
        var value = body.deepCopy();
        // Tenant already scopes the receipt key. Preserve fingerprints from callers that omitted it.
        value.remove("tenantId");
        if (source == null || source.signedClaims() == null) {
            value.remove("taskCreationContext");
            return json.hash(value);
        }
        var context = source.signedClaims();
        var claims = value.putObject("taskCreationContext");
        claims.put("tenant", context.path("tenant").asText()).put("userId", context.path("user").asText())
                .put("sessionId", context.path("session").asText()).put("runId", context.path("run").asText())
                .put("agentId", context.path("agent").asText()).put("skillId", context.path("skillId").asText());
        return json.hash(value);
    }

    private Map<String, Object> link(Map<String, Object> row, ChatSource source) {
        return args("task_id", row.get("task_id"), "tenant_id", row.get("tenant_id"),
                "user_id", row.getOrDefault("owner_id", row.get("creator_id")),
                "session_id", source.sessionId(), "relation_type", "SOURCE", "open_request_id",
                row.get("create_request_id"), "creation_date", row.get("creation_date"), "last_update_date",
                row.get("creation_date"));
    }

    private Result finish(Map<String, Object> row, String hash, ChatSource chatSource) {
        String taskId = (String) row.get("task_id");
        var ack = json.object().put("taskId", taskId).put("status", "PENDING").put("taskVersion", "1")
                .put("assignmentVersion", "1").put("feedSeq", "1");
        var changes = json.array().add(json.object().put("type", TASK_CREATED).put("objectId", taskId));
        String source = "create:" + row.get("create_request_id");
        if (source.length() > 128) {
            source = "create:" + taskId;
        }
        ledger.record(row, new WorkbenchTaskLedger.Event(source, hash, changes, ack), (String) row.get("creator_id"),
                (String) row.get("creator_type"), "CREATE");
        return new Result(true, withReference(ack, chatSource));
    }

    private Result replay(Map<String, Object> prior, String hash, ChatSource source) {
        return new Result(false, withReference(ledger.replay(prior, hash, "CREATE_KEY_CONFLICT"), source));
    }

    private ObjectNode withReference(ObjectNode ack, ChatSource source) {
        if (source != null && access.canSign()) {
            String taskId = ack.path("taskId").asText();
            String runId = source.signedClaims() == null ? store.activeSourceRun(taskId)
                    : source.signedClaims().get("run").textValue();
            String token = access.receipt(taskId, runId, source.sessionId());
            if (token != null) ack.put("referenceToken", token);
        }
        return ack;
    }
}
