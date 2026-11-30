/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.JsonNode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Durable cursors are the queue. Hints never carry authority, content or an offset to jump to. */
@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
public class WorkbenchTaskLive {
    public record Topic(String taskId, String stepId) {
        public Topic {
            if (taskId == null || !taskId.matches("[a-zA-Z0-9_.-]{1,64}")
                    || stepId != null && !stepId.matches("[a-zA-Z0-9_.-]{1,128}")) throw WorkbenchTaskJson.bad("topic");
        }
        public String id() { return WorkbenchTaskSignals.topic(taskId, stepId); }
        public String scope() { return stepId == null ? "TASK" : "STEP"; }
        public static Topic parse(String s) {
            String[] parts = s.split(":", -1);
            if (parts.length >= 2 && parts[0].equals("task")) {
                if (parts.length == 2) return new Topic(parts[1], null);
                if (parts.length == 4 && parts[2].equals("step")) return new Topic(parts[1], parts[3]);
            }
            throw WorkbenchTaskJson.bad("topic");
        }
    }
    public record Delivery(JsonNode envelope) { public boolean idle() { return envelope == null; } }
    private final WorkbenchTaskSignals signals;
    private final WorkbenchTaskQueries queries;
    public WorkbenchTaskLive(WorkbenchTaskSignals signals, WorkbenchTaskQueries queries) {
        this.signals = signals;
        this.queries = queries;
    }
    public static long sequence(String text) {
        if (text == null || !text.matches("0|[1-9][0-9]{0,18}")) throw WorkbenchTaskJson.bad("cursor");
        try { return Long.parseLong(text); }
        catch (NumberFormatException ex) { throw WorkbenchTaskJson.bad("cursor"); }
    }
    public void authorize(UserContext user, Topic t, long after) {
        queries.checkStart(user, t.taskId, t.stepId, after);
    }
    public Flux<Delivery> follow(UserContext user, Topic t, long after) {
        return Flux.defer(() -> {
            var cursor = new AtomicLong(after);
            var more = new AtomicBoolean();
            // Register before the initial tick. Drain a backlog without waiting for another hint.
            // Re-read exactly the next frame with fresh membership/card visibility before each delivery.
            return signals.ticks(t.id()).concatMap(hint -> Mono.fromCallable(() -> {
                var page = queries.events(user, t.taskId, t.stepId, cursor.get(), 1);
                JsonNode item = page.path("items").get(0);
                more.set(page.path("hasMore").booleanValue());
                if (item != null) cursor.set(sequence(item.path("offset").textValue()));
                return new Delivery(item);
            }).subscribeOn(Schedulers.boundedElastic()).repeat(more::get), 1);
        });
    }
}
