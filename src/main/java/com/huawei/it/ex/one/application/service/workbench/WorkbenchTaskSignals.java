/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.Set;

@Component
public class WorkbenchTaskSignals {
    public record Wake(String topic) { }
    public record CardChange(String taskId, String stepId, String waitEventId, String cardId) { }
    public record GroupChange(String taskId, Set<String> summaries, Set<String> refresh, boolean refreshAll) { }

    void groupsChanged(GroupChange change) {
        publisher.publishEvent(change);
    }

    void cardsChanged(String taskId, String stepId, String waitEventId, String cardId) {
        publisher.publishEvent(new CardChange(taskId, stepId, waitEventId, cardId));
    }
    private final ApplicationEventPublisher publisher;
    private final Sinks.Many<String> local = Sinks.many().multicast().directBestEffort();
    public WorkbenchTaskSignals(ApplicationEventPublisher publisher) { this.publisher = publisher; }
    public static String topic(String taskId, String stepId) {
        return "task:" + taskId + (stepId == null ? "" : ":step:" + stepId);
    }
    public void changed(String taskId, String scope) {
        if (scope != null && scope.startsWith("s:")) stepChanged(taskId, scope.substring(2));
        else publisher.publishEvent(new Wake(topic(taskId, null)));
    }
    public void stepChanged(String taskId, String stepId) { publisher.publishEvent(new Wake(topic(taskId, stepId))); }
    @TransactionalEventListener
    void afterCommit(Wake event) { hint(event.topic()); }
    public void hint(String topic) { local.tryEmitNext(topic); }
    public Flux<Long> ticks(String topic) {
        // A lost local hint or a remote commit is recovered from the durable cursor.
        // A change of membership or assignment on the parent also invalidates step projections.
        int step = topic.indexOf(":step:");
        String parent = step < 0 ? topic : topic.substring(0, step);
        return Flux.merge(local.asFlux().filter(h -> h.equals(topic) || h.equals(parent)).map(ignored -> 0L),
                Flux.interval(Duration.ZERO, Duration.ofSeconds(3)).onBackpressureDrop()).onBackpressureLatest();
    }
}
