/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import com.huawei.it.ex.one.application.service.calendar.CalendarRegistrationAuthority;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarRegistration;

import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.servlet.http.HttpServletRequest;
import reactor.core.publisher.Mono;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Optional;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchInternalCalendarController extends WorkbenchCalendarRegistrationHttp {
    public WorkbenchInternalCalendarController(WorkbenchInternalTaskController.Input input,
            Optional<CalendarRegistrationAuthority> authority, WorkbenchCalendarRegistration registration) {
        super(input, authority, registration);
    }

    @PostMapping(path = "/v1/internal/calendars/{calendarId}/activities", consumes = "application/json")
    public Mono<ResponseEntity<ObjectNode>> activities(@PathVariable String calendarId, HttpServletRequest request)
            throws IOException {
        return register(calendarId, input.read(request));
    }
}
