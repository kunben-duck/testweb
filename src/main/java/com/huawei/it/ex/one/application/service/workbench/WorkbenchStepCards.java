/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Card;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.CardBoundary;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Step;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Transaction-local derivation from durable Parts, never a second source of card state. */
final class WorkbenchStepCards {
    static final String TYPE = "workbench.step_card";
    private static final int MAX_DATA_TEXT_CODE_POINTS = 1000;
    private static final Pattern STRICT_DATA_TEXT = Pattern.compile("[\\p{L}\\p{M}\\p{N} _.,()-]*");
    record Scope(String tenant, String taskId, String stepId, Task task, Step step) { }
    private record Revision(String operation, String agent, long assignment, long seq, ObjectNode payload) { }
    private final WorkbenchOutputReader reader;
    private final WorkbenchTaskJson json;
    private final Scope scope;
    private final boolean relaxedWorkflowValidation;
    private final Map<String, Revision> latest = new HashMap<>();
    private CardBoundary boundary;

    WorkbenchStepCards(WorkbenchOutputReader reader, WorkbenchTaskJson json, Scope scope) {
        this(reader, json, scope, false);
    }

    WorkbenchStepCards(WorkbenchOutputReader reader, WorkbenchTaskJson json, Scope scope, boolean relaxedWorkflowValidation) {
        this.reader = reader;
        this.json = json;
        this.scope = scope;
        this.relaxedWorkflowValidation = relaxedWorkflowValidation;
    }

    boolean executor(String agent) {
        if (scope.step() == null || scope.step().assignment() != scope.task().assignmentVersion()) return false;
        for (var item : json.parse(scope.step().executors())) if (agent.equals(item.path("id").textValue())) return true;
        return false;
    }

    private Revision revision(String id) {
        if (latest.containsKey(id)) return latest.get(id);
        Card row = reader.latestCard(scope.taskId(), scope.stepId(), id);
        if (row == null) {
            latest.put(id, null);
            return null;
        }
        var p = json.read(row.payloadJson());
        var result = new Revision(row.operationId(), row.agentId(), row.assignment(), sequence(p), p);
        latest.put(id, result);
        return result;
    }

    ObjectNode accept(ObjectNode frame, long seq, String operation, String agent, Set<String> members) {
        if (!executor(agent)) throw WorkbenchTaskJson.denied();
        String id = WorkbenchTaskJson.id(frame, "cardId");
        String purpose = oneOf(frame, "purpose", Set.of("HUMAN", "SAAS"));
        String action = oneOf(frame, "action", Set.of("UPSERT", "REMOVE"));
        Revision previous = revision(id);
        if (previous != null && !purpose.equals(previous.payload().path("purpose").textValue())) {
            throw WorkbenchTaskJson.conflict("CARD_PURPOSE_CONFLICT");
        }
        var p = json.object().put("source", "domain-agent").put("sourceType", TYPE).put("outputSeq", Long.toString(seq))
                .put("cardId", id).put("purpose", purpose).put("action", action)
                .put("_taskVersion", Long.toString(scope.task().taskVersion()));
        if ("REMOVE".equals(action)) {
            fields(frame, Set.of("type", "cardId", "purpose", "action"));
            if (previous == null) throw WorkbenchTaskJson.conflict("CARD_NOT_FOUND");
            // The tombstone inherits the audience; an absent list is not a new public grant.
            copy(p, previous.payload(), "visibleUserIds", "waitEventId");
        } else {
            describe(frame, p, members);
        }
        latest.put(id, new Revision(operation, agent, scope.task().assignmentVersion(), seq, p));
        return p;
    }

    private void describe(ObjectNode frame, ObjectNode p, Set<String> members) {
        boolean human = "HUMAN".equals(p.path("purpose").asText());
        Set<String> common = Set.of("type", "cardId", "purpose", "action", "appId", "visibleUserIds", "title");
        Set<String> details = human ? Set.of("waitEventId", "cardType", "cardUrl", "data") : Set.of("url");
        frame.fieldNames().forEachRemaining(key -> {
            if (!common.contains(key) && !details.contains(key)) {
                throw WorkbenchTaskJson.bad("CARD_FIELD");
            }
        });
        if (!scope.task().appId().equals(WorkbenchTaskJson.id(frame, "appId"))) throw WorkbenchTaskJson.denied();
        if (frame.has("title")) WorkbenchTaskJson.text(frame, "title", 256);
        if (human || frame.has("visibleUserIds")) setAudience(frame, p, members, human && relaxedWorkflowValidation);
        if (human) {
            WorkbenchTaskJson.id(frame, "waitEventId");
            WorkbenchTaskJson.id(frame, "cardType");
            if (frame.has("cardUrl") && !trusted(WorkbenchTaskJson.text(frame, "cardUrl", 2048))) {
                throw WorkbenchTaskJson.bad("cardUrl");
            }
            validateHumanData(WorkbenchTaskJson.object(frame.get("data")), 0);
        } else {
            if (!trusted(WorkbenchTaskJson.text(frame, "url", 2048))) throw WorkbenchTaskJson.bad("url");
        }
        copy(p, frame, "title", "appId", "waitEventId", "cardType", "cardUrl", "data", "url");
    }

    private static void setAudience(ObjectNode frame, ObjectNode payload, Set<String> members, boolean relaxed) {
        var users = frame.path("visibleUserIds");
        var recipients = payload.putArray("visibleUserIds");
        if (!users.isArray() || users.isEmpty()) {
            if (!relaxed) throw WorkbenchTaskJson.bad("visibleUserIds");
            return;
        }
        for (var user : users) {
            if (user.isTextual() && members.contains(user.textValue())) {
                recipients.add(user.textValue());
            } else if (!relaxed) {
                throw WorkbenchTaskJson.denied();
            }
        }
    }

    static boolean trusted(String text) {
        if (text == null) return false;
        try {
            URI url = URI.create(text);
            if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null || url.getRawUserInfo() != null
                    || url.getPort() > 65535 || url.getPort() == 0) return false;
            if (unsafeUriText(url.getPath()) || unsafeUriText(url.getFragment())) return false;
            return safeQuery(url.getRawQuery()) && safeQuery(url.getRawFragment());
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean safeQuery(String raw) {
        if (raw == null) return true;
        for (String pair : raw.split("[&;]")) {
            String[] kv = pair.split("=", 2);
            String k = URLDecoder.decode(kv[0], StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (unsafeKey(k) || k.matches(".*(redirect|return_?to|callback|ticket|signature|session|bearer).*")) return false;
            if (kv.length == 2 && unsafeUriText(URLDecoder.decode(kv[1], StandardCharsets.UTF_8))) return false;
        }
        return true;
    }

    private static boolean unsafeUriText(String input) {
        if (input == null) return false;
        String s = input.toLowerCase(Locale.ROOT);
        return s.contains("\\") || s.contains("//") || s.contains("<") || s.contains(">")
                || s.matches("(?s).*(javascript:|data:|%[a-f0-9]{2}|[\\p{Cntrl}]).*");
    }

    private void validateHumanData(JsonNode value, int depth) {
        if (depth > 12) throw WorkbenchTaskJson.bad("data");
        if (value.isContainerNode()) {
            value.fieldNames().forEachRemaining(k -> {
                String name = k.toLowerCase(Locale.ROOT);
                if (!k.matches("[A-Za-z][A-Za-z0-9_]{0,63}") || unsafeKey(name)) throw WorkbenchTaskJson.bad("data");
            });
            value.forEach(item -> validateHumanData(item, depth + 1));
        } else if (value.isTextual()) {
            String text = value.textValue();
            if (text.codePointCount(0, text.length()) > MAX_DATA_TEXT_CODE_POINTS
                    || (!relaxedWorkflowValidation && !STRICT_DATA_TEXT.matcher(text).matches())) {
                throw WorkbenchTaskJson.bad("data");
            }
        }
    }

    private static boolean unsafeKey(String k) {
        return k.matches(".*(token|secret|password|credential|cookie|authorization|api_?key|url|href|script|html).*")
                || k.startsWith("on") || Set.of("constructor", "prototype", "src", "style").contains(k);
    }

    ObjectNode project(String op, JsonNode input, String user) {
        if (scope.step() == null || scope.step().removedAt() != null || ended(scope.step().status())
                || ended(scope.task().status())) return null;
        var revision = revision(input.path("cardId").asText());
        if (revision == null || !revision.operation().equals(op) || revision.seq() != sequence(input)) return null;
        if (revision.assignment() != scope.task().assignmentVersion() || !executor(revision.agent())) return null;
        ObjectNode p = revision.payload();
        long invalidatedAt = boundary().invalidatedAt();
        if (invalidatedAt > 0 && p.path("_taskVersion").asLong(-1) < invalidatedAt) return null;
        if (!audience(p, user)) return null;
        if ("HUMAN".equals(p.path("purpose").asText()) && !actionable(p)) return null;
        ObjectNode result = json.object();
        copy(result, p, "source", "sourceType", "cardId", "purpose", "action", "outputSeq");
        if ("UPSERT".equals(p.path("action").textValue())) {
            if (!scope.task().appId().equals(p.path("appId").textValue())) return null;
            if ("SAAS".equals(p.path("purpose").textValue()) && !trusted(p.path("url").textValue())) return null;
            copy(result, p, "title", "appId", "url", "cardType", "data", "waitEventId");
            copyCardUrl(result, p.path("cardUrl").textValue());
        }
        return result;
    }

    static void copyCardUrl(ObjectNode target, String url) {
        if (trusted(url)) target.put("cardUrl", url);
    }

    private boolean actionable(ObjectNode p) {
        String current = waitEventId();
        if (current == null || !current.equals(p.path("waitEventId").textValue())) return false;
        return !reader.handledCard(scope.taskId(), scope.stepId(), current, p.path("cardId").textValue());
    }

    String waitEventId() {
        if (scope.step() == null || !"WAITING_HUMAN".equals(scope.step().status())) return null;
        CardBoundary current = boundary();
        return current == null ? null : current.waitEventId();
    }

    private CardBoundary boundary() {
        if (boundary == null) boundary = reader.cardBoundary(scope.taskId(), scope.stepId());
        return boundary;
    }

    private static boolean audience(JsonNode p, String user) {
        if (!p.has("visibleUserIds")) return "SAAS".equals(p.path("purpose").textValue());
        if (!p.path("visibleUserIds").isArray()) return false;
        for (var member : p.path("visibleUserIds")) if (user.equals(member.textValue())) return true;
        return false;
    }

    static void copy(ObjectNode into, JsonNode from, String... keys) {
        for (String key : keys) if (from.has(key)) into.set(key, from.get(key));
    }

    static void fields(ObjectNode frame, Set<String> allowed) {
        frame.fieldNames().forEachRemaining(key -> { if (!allowed.contains(key)) throw WorkbenchTaskJson.bad("FIELD"); });
    }

    private static String oneOf(JsonNode frame, String key, Set<String> allowed) {
        String v = WorkbenchTaskJson.text(frame, key, 16);
        if (!allowed.contains(v)) throw WorkbenchTaskJson.bad(key);
        return v;
    }

    private static boolean ended(String state) { return Set.of("SKIPPED", "COMPLETED", "TERMINATED").contains(state); }
    private static long sequence(JsonNode p) { return WorkbenchTaskJson.positive(p, "outputSeq"); }
}
