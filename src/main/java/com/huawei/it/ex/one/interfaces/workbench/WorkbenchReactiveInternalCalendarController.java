/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import com.huawei.it.ex.one.application.service.calendar.CalendarRegistrationAuthority;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarRegistration;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;

import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchReactiveInternalCalendarController extends WorkbenchCalendarRegistrationHttp {
    public WorkbenchReactiveInternalCalendarController(WorkbenchInternalTaskController.Input input,
            Optional<CalendarRegistrationAuthority> authority, WorkbenchCalendarRegistration registration) {
        super(input, authority, registration);
    }

    @PostMapping(path = "/v1/internal/calendars/{calendarId}/activities", consumes = "application/json")
    public Mono<ResponseEntity<ObjectNode>> activities(@PathVariable String calendarId, ServerHttpRequest request) {
        if (request.getHeaders().getContentLength() > input.limit()) return Mono.error(tooLarge());
        return DataBufferUtils.join(request.getBody(), input.limit()).map(buffer -> {
            try {
                if (buffer.readableByteCount() > input.limit()) throw tooLarge();
                byte[] data = new byte[buffer.readableByteCount()];
                buffer.read(data);
                return data;
            } finally {
                DataBufferUtils.release(buffer);
            }
        }).onErrorMap(DataBufferLimitException.class, error -> tooLarge())
                .switchIfEmpty(Mono.error(() -> WorkbenchTaskJson.bad("JSON")))
                .flatMap(data -> Mono.fromCallable(() -> input.parse(data)).subscribeOn(Schedulers.boundedElastic()))
                .flatMap(body -> register(calendarId, body));
    }

    private static WorkbenchTaskFault tooLarge() {
        return new WorkbenchTaskFault(413, "BATCH_TOO_LARGE");
    }
}
