/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarRegistration;

import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.http.ResponseEntity;

abstract class WorkbenchCalendarRegistrationHttp extends WorkbenchTaskHttpErrors {
    protected final WorkbenchInternalTaskController.Input input;
    private final WorkbenchCalendarRegistration registration;

    WorkbenchCalendarRegistrationHttp(WorkbenchInternalTaskController.Input input,
            WorkbenchCalendarRegistration registration) {
        this.input = input;
        this.registration = registration;
    }

    protected Mono<ResponseEntity<ObjectNode>> register(String calendarId, ObjectNode body) {
        return Mono.fromCallable(() -> registration.register(calendarId, body))
                .subscribeOn(Schedulers.boundedElastic())
                .map(result -> ResponseEntity.status(result.created() ? 201 : 200).body(result.response()));
    }
}
