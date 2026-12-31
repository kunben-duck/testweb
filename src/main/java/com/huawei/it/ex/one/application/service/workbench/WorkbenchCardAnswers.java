/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatMessagePart;
import com.huawei.it.ex.one.domain.chat.ChatMessagePartDraft;
import com.huawei.it.ex.one.domain.notification.UserNotification;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The private snapshot belongs to the original Part; only an authorized personal view can open it. */
@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
public class WorkbenchCardAnswers {
    public static final String UPDATED = "session.card.updated";
    private static final String REFERENCE = "workbench.human.reference";
    private static final String GROUP_REFERENCE = "workbench.group.reference";
    private static final String SCENE = "diyCardScene";
    private static final int GROUP_BATCH = 256;
    private final WorkbenchCardAnswerStore store;
    private final WorkbenchTaskJson json;
    private final WorkbenchProperties properties;

    public WorkbenchCardAnswers(WorkbenchCardAnswerStore store, WorkbenchTaskJson json, WorkbenchProperties properties) {
        this.store = store;
        this.json = json;
        this.properties = properties;
    }

    public record Queued() { }

    @EventListener
    public Queued stageGroups(WorkbenchTaskSignals.GroupChange change) {
        var key = args("taskId", change.taskId(), "now", Instant.now());
        if (!change.refreshAll()) key.put("ids", change.refresh());
        int affected = store.refreshGroupAnswers(key);
        if (change.summaries().isEmpty()) return affected > 0 ? new Queued() : null;
        key.put("ids", change.summaries());
        key.put("take", GROUP_BATCH);
        // The task lock serializes registrations. Each insert removes its keys from the next page.
        List<Map<String, Object>> targets;
        do {
            targets = store.groupAnswerTargets(key);
            if (targets.isEmpty()) break;
            key.put("targets", targets);
            int inserted = store.queueGroupAnswers(key);
            if (inserted != targets.size()) throw new IllegalStateException("Incomplete group answer registration");
            affected += inserted;
        } while (targets.size() == GROUP_BATCH);
        return affected > 0 ? new Queued() : null;
    }

    /** Synchronous with the originating transaction, before the workbench ACK. */
    @EventListener
    public Queued stage(WorkbenchTaskSignals.CardChange change) {
        var key = args("taskId", change.taskId(), "stepId", change.stepId(), "waitEventId", change.waitEventId(),
                "cardId", change.cardId(), "now", Instant.now());
        int affected = store.refreshAnswers(key);
        if (change.cardId() != null) {
            var sessions = store.answerSessions(key);
            if (!sessions.isEmpty()) {
                key.put("ids", sessions);
                affected += store.queueAnswers(key);
            }
        }
        return affected > 0 ? new Queued() : null;
    }

    public static ChatMessagePartDraft reference() {
        return new ChatMessagePartDraft("CARD", REFERENCE, null, "工作台待办", "INFO", "answer", "hidden",
                false, Map.of());
    }

    public static ChatMessagePartDraft groupReference() {
        return new ChatMessagePartDraft("CARD", GROUP_REFERENCE, null, "分组摘要", "INFO", "answer", "hidden",
                false, Map.of());
    }

    public record Snapshot(String hash, String payloadJson) { }

    public Snapshot snapshot(Map<String, Object> delivery) {
        authorize(delivery, (String) delivery.get("tenant_id"), (String) delivery.get("user_id"),
                (String) delivery.get("session_id"));
        var rows = store.answerCards(delivery);
        if (rows.isEmpty()) return new Snapshot(null, null);
        var row = rows.getFirst();
        var payload = json.tree(payload(row, Instant.now()));
        String payloadJson = payload.toString();
        var view = json.object().put("title", title(row));
        // Only the clock boundaries belong in the deduplication key, not a ticking duration.
        if (row.get("group_id") != null && row.get("started_at") != null) {
            ((ObjectNode) payload.get(SCENE)).remove("elapsedSeconds");
            view.put("startedAt", WorkbenchQueryView.instant(row.get("started_at")).toString());
            if (row.get("finished_at") != null) view.put("finishedAt", WorkbenchQueryView.instant(row.get("finished_at")).toString());
        }
        view.set("payload", payload);
        return new Snapshot(json.hash(view), payloadJson);
    }

    public List<ChatMessage> enrich(UserContext user, String sessionId, List<ChatMessage> messages) {
        var ids = messages.stream().filter(m -> m.parts().stream().anyMatch(WorkbenchCardAnswers::isReference))
                .map(ChatMessage::id).toList();
        if (ids.isEmpty()) return messages;
        var byMessage = new HashMap<String, Map<String, Object>>();
        for (var row : visible(user, sessionId, ids)) {
            byMessage.put((String) row.get("message_id"), row);
        }
        var now = Instant.now();
        return messages.stream().map(message -> {
            var row = byMessage.get(message.id());
            if (row == null) return message;
            return message.withParts(message.parts().stream()
                    .map(part -> isReference(part) && part.id().equals(row.get("part_id")) ? render(part, row, now) : part)
                    .toList());
        }).toList();
    }

    private List<Map<String, Object>> visible(UserContext user, String sessionId, List<String> ids) {
        var key = args("ids", ids);
        authorize(key, user.tenantId(), user.ownerUserId(), sessionId);
        return store.answerCards(key);
    }

    private void authorize(Map<String, Object> key, String tenant, String user, String sessionId) {
        key.putAll(args("tenant", tenant, "user", user, "sessionId", sessionId,
                "audience", json.array().add(user).toString()));
    }

    private static boolean isReference(ChatMessagePart part) {
        return "CARD".equals(part.partType()) && part.runId() == null
                && (REFERENCE.equals(part.sourceType()) || GROUP_REFERENCE.equals(part.sourceType()));
    }

    private static String title(Map<String, Object> row) {
        return row.get("title") instanceof String title ? title : "工作台待办";
    }

    // Rebuild even old Part snapshots from the current authorized workbench view.
    private ObjectNode scene(Map<String, Object> row, Instant now) {
        if (row.get("group_id") instanceof String groupId) {
            var group = json.object().put("type", "GROUP_SUMMARY")
                    .put("stepId", (String) row.get("step_id"))
                    .put("groupId", groupId).put("title", title(row)).put("summary", (String) row.get("summary"));
            WorkbenchQueryView.cardTask(group, row);
            WorkbenchQueryView.elapsed(group, row, now);
            return group;
        }
        return WorkbenchConfirmationHistory.card(json, row);
    }

    private Map<String, Object> payload(Map<String, Object> row, Instant now) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("source", "domain-agent");
        payload.put("sourceType", SCENE);
        payload.put("cardType", SCENE);
        payload.put("cardSources", List.of(SCENE));
        payload.put(SCENE, scene(row, now));
        var status = row.get("card_status");
        String url = properties.getChatCardUrl();
        if (WorkbenchStepCards.trusted(url)) {
            payload.put("cardUrl", url);
        }
        if (status != null) payload.put("workbenchStatus", status);
        payload.put("canHandle", "PENDING".equals(status));
        if (row.get("result_summary") != null) payload.put("resultSummary", row.get("result_summary"));
        return payload;
    }

    private ChatMessagePart render(ChatMessagePart part, Map<String, Object> row, Instant now) {
        return new ChatMessagePart(part.id(), part.tenantId(), part.userId(), part.sessionId(), part.messageId(),
                null, "CARD", SCENE, null, title(row), "INFO", "answer",
                "inline", true, payload(row, now), part.partOrder(), part.createdAt());
    }

    /** Resolve the Redis hint locally for this authenticated socket, not at publication time. */
    public UserNotification notification(UserContext user, UserNotification hint) {
        if (!(hint.data().get("sessionId") instanceof String sessionId)
                || !(hint.data().get("messageId") instanceof String messageId)) return hint;
        var rows = visible(user, sessionId, List.of(messageId));
        if (rows.isEmpty()) return new UserNotification(UPDATED, Map.of(
                "sessionId", sessionId, "messageId", messageId, "unavailable", true));
        var row = rows.getFirst();
        var answer = json.object().put("sessionId", sessionId).put("messageId", messageId)
                .put("role", "assistant").put("content", "").putNull("runId")
                .put("createdAt", WorkbenchQueryView.instant(row.get("created_at")).toString());
        WorkbenchQueryView.text(answer, row, "parent_message_id", "parentMessageId", "channel", "channel");
        answer.put("nodeOrder", ((Number) row.get("node_order")).longValue());
        answer.put("treeDepth", ((Number) row.get("tree_depth")).intValue());
        answer.put("siblingIndex", ((Number) row.get("sibling_index")).intValue());
        var part = answer.putArray("parts").addObject().put("partId", (String) row.get("part_id"))
                .put("messageId", messageId).put("partType", "CARD").put("sourceType", SCENE)
                .put("title", title(row)).put("status", "INFO").put("channel", "answer")
                .put("displayHint", "inline").put("visible", true)
                .put("partOrder", ((Number) row.get("part_order")).intValue())
                .put("createdAt", WorkbenchQueryView.instant(row.get("part_created_at")).toString());
        part.set("payload", json.tree(payload(row, Instant.now())));
        return new UserNotification(UPDATED, Map.of("sessionId", sessionId, "messageId", messageId, "message", answer));
    }
}
