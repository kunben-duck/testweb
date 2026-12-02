/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.identity;

import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.domain.auth.UserContext;

import reactor.core.publisher.Mono;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

/** Captures the chat provider's user once at ingress, before shifting to a worker. */
@Component
public final class WorkbenchIdentityTrust {
    private final AuthContextProvider provider;
    private final boolean reactive;
    public WorkbenchIdentityTrust(AuthContextProvider selected) {
        this(selected, null);
    }
    @Autowired
    public WorkbenchIdentityTrust(AuthContextProvider selected, ApplicationContext context) {
        this.provider = selected;
        this.reactive = context instanceof ReactiveWebApplicationContext;
    }

    /** For shared MVC/WebFlux controllers: capture before scheduling any blocking application work. */
    public Mono<UserContext> captureUser() {
        return reactive ? requireUserReactive() : Mono.just(requireUser());
    }

    /** Capture once at servlet ingress, before asynchronous work. */
    public UserContext requireUser() {
        return checked(provider.resolve());
    }

    public Mono<UserContext> requireUserReactive() {
        if (provider instanceof VerifiedWorkbenchIdentity reactiveProvider) {
            return Mono.defer(reactiveProvider::resolveReactive).map(this::checked)
                    .switchIfEmpty(Mono.error(WorkbenchIdentityTrust::missing));
        }
        return Mono.just(requireUser());
    }

    private UserContext checked(UserContext user) {
        if (user == null || user.tenantId() == null || user.tenantId().isBlank()
                || user.ownerUserId() == null || user.ownerUserId().isBlank()) throw missing();
        return user;
    }
    private static WorkbenchTaskFault missing() {
        return new WorkbenchTaskFault(401, "VERIFIED_USER_IDENTITY_REQUIRED");
    }
}
