/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.identity;

import com.huawei.it.ex.one.domain.auth.UserContext;

import reactor.core.publisher.Mono;

import java.util.Optional;
import java.util.Set;

/** Enterprise authorization decisions. Never construct a grant from forwarded identity headers or request JSON. */
public interface WorkbenchAuthorizationPort {
    /** A request-scoped snapshot. All three permission sets apply only to this (tenant, app). */
    record MachineGrant(String tenant, String app, Set<String> agents, Set<String> delegatedUsers,
                        Set<String> handoffCandidates) {
        public MachineGrant {
            agents = agents == null ? Set.of() : Set.copyOf(agents);
            delegatedUsers = delegatedUsers == null ? Set.of() : Set.copyOf(delegatedUsers);
            handoffCandidates = handoffCandidates == null ? Set.of() : Set.copyOf(handoffCandidates);
        }
    }

    /** Capture from authenticated enterprise context on the servlet request thread. */
    default Optional<MachineGrant> machine() { return Optional.empty(); }

    /** Resolve from the authenticated subscriber context; no thread-local fallback. */
    default Mono<MachineGrant> machineReactive() { return Mono.empty(); }

    record CreationScope(UserContext user, String session, String run, String agent, String skill) { }

    /** Authorize this exact server-side Run and outbound agent/skill. No ambient HTTP identity on the chat worker. */
    default Optional<String> creationApp(CreationScope scope) { return Optional.empty(); }
}
