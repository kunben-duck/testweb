/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat.websocket;

import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskLive;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskSessions;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatWebSocketEnvelopeDto;

import com.fasterxml.jackson.databind.JsonNode;

import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
final class WorkbenchTaskTopicSubscriptions {
    private final WorkbenchTaskLive live;
    private final WorkbenchTaskSessions sessions;
    private final LocalWebSocketConnectionRegistry registry;
    WorkbenchTaskTopicSubscriptions(WorkbenchTaskLive live, WorkbenchTaskSessions sessions, LocalWebSocketConnectionRegistry registry) {
        this.live = live;
        this.sessions = sessions;
        this.registry = registry;
    }
    record Request(String connection, String command, String topic, long after) { }
    static WorkbenchTaskFault slowConsumer() { return new WorkbenchTaskFault(410, "TASK_REFRESH_REQUIRED"); }

    Mono<Void> subscribe(String connection, UserContext user, ChatWebSocketOutbound out, JsonNode root, String command) {
        try {
            long after = WorkbenchTaskLive.sequence(root.path("afterSeq").textValue());
            return subscribe(new Request(connection, command, root.path("topicId").textValue(), after), user, out);
        } catch (WorkbenchTaskFault invalid) {
            out.emit(ChatWebSocketEnvelopeDto.error(command, "INVALID_TASK_CURSOR", "Invalid task cursor"));
            return Mono.empty();
        }
    }

    Mono<Void> subscribe(Request r, UserContext user, ChatWebSocketOutbound out) {
        return Mono.fromRunnable(() -> {
            sessions.requireVerified();
            var connection = registry.get(r.connection).orElse(null);
            if (connection == null) return;
            if (!connection.tenantId().equals(user.tenantId()) || !connection.userId().equals(user.ownerUserId())) {
                throw new WorkbenchTaskFault(403, "TASK_CONNECTION_IDENTITY_MISMATCH");
            }
            var topic = WorkbenchTaskLive.Topic.parse(r.topic);
            live.authorize(user, topic, r.after);
            Disposable.Swap holder = Disposables.swap();
            if (registry.get(r.connection).orElse(null) != connection) return;
            registry.subscribe(r.connection, r.topic, null, r.after, holder);
            try {
                out.emit(ChatWebSocketEnvelopeDto.reply(r.command, Map.of("type", "subscribe", "topicId", r.topic)));
                if (holder.isDisposed()) return;
                holder.update(live.follow(user, topic, r.after).filter(d -> !d.idle()).subscribe(delivery -> {
                    if (holder.isDisposed()) return;
                    var frame = delivery.envelope();
                    out.emit(new ChatWebSocketEnvelopeDto(null, "task-event", r.topic, frame.path("offset").textValue(),
                            null, null, null, null, Map.of("event", frame.at("/details/event"))));
                }, error -> {
                    try {
                        if (!holder.isDisposed()) reject(r, out, error);
                    } finally {
                        registry.unsubscribe(r.connection, r.topic, holder);
                    }
                }, () -> registry.unsubscribe(r.connection, r.topic, holder)));
            } catch (RuntimeException ex) {
                registry.unsubscribe(r.connection, r.topic, holder);
                throw ex;
            }
        }).subscribeOn(Schedulers.boundedElastic()).then().onErrorResume(error -> {
            reject(r, out, error);
            return Mono.empty();
        });
    }
    private void reject(Request r, ChatWebSocketOutbound out, Throwable failure) {
        String code = failure instanceof WorkbenchTaskFault fault && fault.status() == 410
                ? "TASK_REFRESH_REQUIRED" : "TASK_SUBSCRIBE_REJECTED";
        out.emit(new ChatWebSocketEnvelopeDto(r.command, "error", r.topic, null, null, null, code,
                "Task subscription unavailable", null));
    }
}
