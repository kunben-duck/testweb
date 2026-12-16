/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.integration.workbench.TaskOwnerNameProvider;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository.Link;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskLive;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskQueries;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskSessions;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

@RestController
@RequestMapping("/v1/chat/tasks")
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
public class WorkbenchTaskController extends WorkbenchTaskHttpErrors {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(WorkbenchTaskController.class);
    private final WorkbenchTaskQueries queries;
    private final WorkbenchTaskSessions sessions;
    private final WorkbenchIdentityTrust identity;
    private final WorkbenchTaskLive live;
    private TaskOwnerNameProvider ownerNames;

    @Autowired(required = false)
    void setTaskOwnerNameProvider(TaskOwnerNameProvider provider) {
        this.ownerNames = provider;
    }

    public WorkbenchTaskController(WorkbenchTaskQueries queries, WorkbenchTaskSessions sessions,
            WorkbenchIdentityTrust identity, WorkbenchTaskLive live) {
        this.queries = queries;
        this.sessions = sessions;
        this.identity = identity;
        this.live = live;
    }
    private <T> Mono<T> read(Function<UserContext, T> work) {
        return identity.captureUser().flatMap(user ->
                Mono.fromCallable(() -> work.apply(user)).subscribeOn(Schedulers.boundedElastic()));
    }
    @GetMapping
    public Mono<ObjectNode> list(@RequestParam Map<String, String> filters, @RequestParam(defaultValue = "50") int limit) {
        return read(u -> withOwnerNames(u, queries.list(u, filters, limit)));
    }
    @GetMapping("/{taskId}")
    public Mono<ObjectNode> detail(@PathVariable String taskId, @RequestParam(required = false) String include) {
        return read(u -> withOwnerNames(u, queries.detail(u, taskId, include)));
    }

    private record Owner(String id, String originalName) { }

    // 在任务查询事务结束后解析姓名。仅在本次响应内复用结果，保留各任务自己的原名。
    private ObjectNode withOwnerNames(UserContext viewer, ObjectNode response) {
        if (ownerNames == null) return response;
        Iterable<JsonNode> tasks = response.has("items") ? response.get("items") : List.of(response);
        var ids = new LinkedHashSet<String>();
        for (var task : tasks) {
            String id = task.path("owner").path("id").textValue();
            if (id != null && !id.isBlank()) ids.add(id);
        }
        if (ids.isEmpty()) return response;
        TaskOwnerNameProvider lookup;
        try {
            lookup = ownerNames.forQuery(viewer, ids);
        } catch (RuntimeException failure) {
            LOG.warn("Task owner name lookup failed, using stored names. type={}", failure.getClass().getSimpleName());
            return response;
        }
        var names = new HashMap<Owner, String>();
        for (var task : tasks) {
            if (!(task.get("owner") instanceof ObjectNode owner)) continue;
            String id = owner.path("id").textValue();
            if (id == null || id.isBlank()) continue;
            var key = new Owner(id, owner.path("name").textValue());
            String name = names.computeIfAbsent(key, k -> resolveOwnerName(lookup, k));
            if (name != null) owner.put("name", name);
        }
        return response;
    }

    private String resolveOwnerName(TaskOwnerNameProvider lookup, Owner owner) {
        try {
            String name = lookup.resolveName(owner.id(), owner.originalName());
            return name == null || name.isBlank() ? owner.originalName() : name;
        } catch (RuntimeException failure) {
            LOG.warn("Task owner name lookup failed, using stored name. type={}", failure.getClass().getSimpleName());
            return owner.originalName();
        }
    }

    @GetMapping("/{taskId}/events")
    public Mono<ObjectNode> events(@PathVariable String taskId, @RequestParam String afterFeedSeq,
            @RequestParam(defaultValue = "50") int limit) {
        return read(u -> queries.events(u, taskId, null, WorkbenchTaskLive.sequence(afterFeedSeq), limit))
                .onErrorMap(WorkbenchTaskController::gap, ignored -> new Refresh(new WorkbenchTaskLive.Topic(taskId, null)));
    }
    @GetMapping("/{taskId}/process")
    public Mono<ObjectNode> process(@PathVariable String taskId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return read(u -> queries.process(u, taskId, null, cursor, limit));
    }
    @GetMapping("/{taskId}/steps/{stepId}/process")
    public Mono<ObjectNode> process(@PathVariable String taskId, @PathVariable String stepId,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "50") int limit,
            @RequestParam Map<String, String> params) {
        return read(u -> {
            String raw = params.get("confirmationLimit");
            Integer size;
            try {
                size = raw == null ? null : Integer.valueOf(raw);
            } catch (NumberFormatException ex) {
                throw WorkbenchTaskJson.bad("confirmationLimit");
            }
            var options = new WorkbenchTaskQueries.StepProcessOptions(cursor, limit, params.get("include"),
                    params.get("confirmationCursor"), size);
            return queries.stepProcess(u, taskId, stepId, options);
        });
    }
    @GetMapping("/{taskId}/logs")
    public Mono<ObjectNode> logs(@PathVariable String taskId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return read(u -> queries.logs(u, taskId, cursor, limit));
    }
    @GetMapping("/{taskId}/sessions")
    public Mono<WorkbenchTaskSessions.SessionPage> sessions(@PathVariable String taskId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return read(u -> sessions.list(u, taskId, cursor, limit));
    }
    @PostMapping("/{taskId}/sessions")
    public Mono<ResponseEntity<Link>> open(@PathVariable String taskId, @RequestBody ObjectNode body) {
        return read(u -> {
            if (body.size() != 1) throw WorkbenchTaskJson.bad("session");
            var opened = sessions.open(u, taskId, WorkbenchTaskJson.text(body, "requestId", 128));
            return ResponseEntity.status(opened.created() ? 201 : 200).body(opened.session());
        });
    }

    @GetMapping(value = "/{taskId}/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<ResponseEntity<Flux<ServerSentEvent<Object>>>> stream(@PathVariable String taskId, @RequestParam String scope,
            @RequestParam(required = false) String stepId, @RequestParam(required = false) String afterSeq,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastId) {
        return read(u -> {
            if (!("TASK".equals(scope) && stepId == null || "STEP".equals(scope) && stepId != null)) {
                throw WorkbenchTaskJson.bad("scope");
            }
            var t = new WorkbenchTaskLive.Topic(taskId, stepId);
            long after = WorkbenchTaskLive.sequence(lastId != null ? lastId : afterSeq);
            try {
                live.authorize(u, t, after);
            } catch (WorkbenchTaskFault fault) {
                if (gap(fault)) throw new Refresh(t);
                throw fault;
            }
            var events = live.follow(u, t, after).map(d -> d.idle()
                    ? ServerSentEvent.builder().comment("keepalive").build()
                    : ServerSentEvent.builder((Object)d.envelope()).event("task-event")
                            .id(d.envelope().path("offset").textValue()).build())
                    .onErrorResume(ex -> gap(ex) ? Flux.just(ServerSentEvent.builder((Object)refreshBody(t))
                            .event("refresh-required").build()) : Flux.empty());
            return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).cacheControl(CacheControl.noStore())
                    .header("X-Accel-Buffering", "no").body(events);
        });
    }
    private static boolean gap(Throwable ex) { return ex instanceof WorkbenchTaskFault f && f.status() == 410; }
    private static Map<String, String> refreshBody(WorkbenchTaskLive.Topic t) {
        return t.stepId() == null ? Map.of("code", "TASK_REFRESH_REQUIRED", "scope", "TASK")
                : Map.of("code", "TASK_REFRESH_REQUIRED", "scope", "STEP", "stepId", t.stepId());
    }
    private static final class Refresh extends RuntimeException {
        final WorkbenchTaskLive.Topic topic;
        Refresh(WorkbenchTaskLive.Topic topic) { this.topic = topic; }
    }
    @ExceptionHandler(Refresh.class)
    public ResponseEntity<Map<String, String>> refresh(Refresh error) {
        return ResponseEntity.status(410).contentType(MediaType.APPLICATION_JSON).body(refreshBody(error.topic));
    }
}
