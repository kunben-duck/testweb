/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import reactor.core.publisher.Mono;

import java.util.Set;

/** Enterprise integration point. There is deliberately no permissive default implementation. */
@FunctionalInterface
public interface CalendarRegistrationAuthority {
    /**
     * Authenticate the machine and authorize this calendar write, including replay, against
     * a verified, still-valid user delegation for offline task creation. The two arguments
     * are untrusted locators, never evidence of service identity, delegation or chat provenance.
     * Capture servlet identity at entry; reactive integrations may use subscriber context.
     */
    Mono<Grant> authorize(String calendarId, String requestId);

    /**
     * delegationRef is a durable business reference, never a token. creationChatSkillId may
     * be null; populate it only from the actual outbound route of the verified originating run.
     * registeringSubject is the authenticated creator, not necessarily the target business agent.
     */
    record Grant(String calendarId, String tenantId, String appId, String arrangerId, String delegationRef,
            String registeringSubject, String creationChatSkillId, Set<String> allowedAgentIds) {
        public Grant {
            allowedAgentIds = allowedAgentIds == null ? Set.of() : Set.copyOf(allowedAgentIds);
        }
    }
}
