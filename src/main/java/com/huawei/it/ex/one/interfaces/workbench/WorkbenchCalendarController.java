/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarService;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.security.ApplicationAuthContextProvider;

import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.function.Function;

@RestController
@RequestMapping("/v1/chat/calendars")
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarController extends WorkbenchTaskHttpErrors {
    private final WorkbenchCalendarService calendars;
    private final WorkbenchIdentityTrust identity;
    private final boolean placeholder;

    public WorkbenchCalendarController(WorkbenchCalendarService calendars, WorkbenchIdentityTrust identity,
            AuthContextProvider selectedProvider) {
        this.calendars = calendars;
        this.identity = identity;
        // The built-in local provider returns a fixed demo identity even on anonymous requests.
        this.placeholder = selectedProvider instanceof ApplicationAuthContextProvider;
    }

    @PostMapping(consumes = "application/json")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<ObjectNode> create(@RequestBody ObjectNode body) {
        return authenticated(user -> calendars.create(user, body));
    }

    @GetMapping
    public Mono<ObjectNode> list() {
        return authenticated(calendars::list);
    }

    @GetMapping("/{calendarId}/activities")
    public Mono<ObjectNode> reminders(@PathVariable String calendarId, @RequestParam MultiValueMap<String, String> params) {
        return authenticated(user -> {
            // POC: only a forward keyset page, without date/participant filters.
            if (!Set.of("limit", "cursor").containsAll(params.keySet())) throw WorkbenchTaskJson.bad("query");
            for (var values : params.values()) {
                if (values.size() != 1 || values.getFirst() == null || values.getFirst().isBlank()) {
                    throw WorkbenchTaskJson.bad("query");
                }
            }
            String size = params.getFirst("limit");
            if (size != null && !size.matches("[1-9][0-9]{0,2}")) throw WorkbenchTaskJson.bad("limit");
            return calendars.reminders(user, calendarId, size == null ? 50 : Integer.parseInt(size), params.getFirst("cursor"));
        });
    }

    private <T> Mono<T> authenticated(Function<UserContext, T> work) {
        if (placeholder) throw unauthenticated();
        Mono<UserContext> user;
        try {
            user = identity.captureUser();
        } catch (SecurityException ex) {
            throw unauthenticated();
        }
        return user.onErrorMap(SecurityException.class, ex -> unauthenticated())
                .flatMap(u -> Mono.fromCallable(() -> work.apply(u)).subscribeOn(Schedulers.boundedElastic()));
    }

    private static WorkbenchTaskFault unauthenticated() {
        return new WorkbenchTaskFault(401, "VERIFIED_USER_IDENTITY_REQUIRED");
    }
}
