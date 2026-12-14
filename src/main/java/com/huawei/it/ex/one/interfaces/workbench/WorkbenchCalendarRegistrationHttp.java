/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import com.huawei.it.ex.one.application.service.calendar.CalendarRegistrationAuthority;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarRegistration;

import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.http.ResponseEntity;

import java.util.Optional;

abstract class WorkbenchCalendarRegistrationHttp extends WorkbenchTaskHttpErrors {
    protected final WorkbenchInternalTaskController.Input input;
    private final CalendarRegistrationAuthority authority;
    private final WorkbenchCalendarRegistration registration;

    WorkbenchCalendarRegistrationHttp(WorkbenchInternalTaskController.Input input,
            Optional<CalendarRegistrationAuthority> authority, WorkbenchCalendarRegistration registration) {
        this.input = input;
        this.authority = authority.orElse((calendarId, requestId) -> Mono.empty());
        this.registration = registration;
    }

    protected Mono<ResponseEntity<ObjectNode>> register(String calendarId, ObjectNode body) {
        String requestId = WorkbenchCalendarRegistration.requestId(body);
        var grant = authority.authorize(calendarId, requestId);
        return grant.switchIfEmpty(Mono.error(WorkbenchCalendarRegistration::denied))
                .flatMap(g -> Mono.fromCallable(() -> registration.register(calendarId, body, g))
                        .subscribeOn(Schedulers.boundedElastic()))
                .map(result -> ResponseEntity.status(result.created() ? 201 : 200).body(result.response()));
    }
}
