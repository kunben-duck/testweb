/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillCacheInvalidator;
import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.common.error.SystemErrorCode;
import com.huawei.it.ex.one.common.error.SystemErrorLogEntry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.auth.UserContext;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Tenant-scoped eviction. Access to this endpoint is authorized by the enterprise gateway. */
@RestController
public class DomainAgentSkillCacheController {
    private static final AppLogger log = AppLoggerFactory.getLogger(DomainAgentSkillCacheController.class);

    private final AuthContextProvider auth;
    private final DomainAgentSkillCacheInvalidator cache;
    private final Scheduler ioScheduler;

    public DomainAgentSkillCacheController(AuthContextProvider auth, DomainAgentSkillCacheInvalidator cache,
            @Qualifier("agentDataPersistenceIoScheduler") Scheduler ioScheduler) {
        this.auth = auth;
        this.cache = cache;
        this.ioScheduler = ioScheduler;
    }

    @PostMapping("/v1/internal/domain-agent/skills/{skillId}/cache/invalidate")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> invalidate(@PathVariable("skillId") String skillId) {
        String tenantId = currentTenant();
        if (skillId.isBlank() || skillId.contains(":")) {
            throw new IllegalArgumentException("Invalid skillId for cache invalidation");
        }
        return Mono.<Void>fromRunnable(() -> cache.invalidate(tenantId, skillId.trim()))
                .subscribeOn(ioScheduler)
                .onErrorMap(RuntimeException.class, ex -> {
                    log.warn(SystemErrorLogEntry.builder(SystemErrorCode.REDIS_WRITE_FAILED,
                                    "Skill cache invalidation was not confirmed")
                            .operation("domain-agent-skill-config.cache.invalidate")
                            .attribute("failureType", ex.getClass().getSimpleName()).build());
                    return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "Skill cache invalidation was not confirmed");
                });
    }

    private String currentTenant() {
        UserContext user;
        try {
            user = auth.resolve();
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Tenant context unavailable");
        }
        if (user == null || user.tenantId() == null || user.tenantId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Tenant context unavailable");
        }
        // Existing cache keys join the two IDs with ':'. Ambiguous keys must expire naturally.
        if (user.tenantId().contains(":")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Ambiguous tenant cache key");
        }
        return user.tenantId().trim();
    }
}
