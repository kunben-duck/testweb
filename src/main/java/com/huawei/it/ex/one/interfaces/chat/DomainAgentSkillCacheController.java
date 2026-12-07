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
import com.huawei.it.ex.one.interfaces.chat.dto.InvalidateSkillCacheRequest;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Tenant-scoped eviction. Access to this endpoint is authorized by the enterprise gateway. */
@RestController
public class DomainAgentSkillCacheController {
    private static final AppLogger log = AppLoggerFactory.getLogger(DomainAgentSkillCacheController.class);
    private static final int MAX_BATCH_SIZE = 100;
    private static final int MAX_SKILL_ID_CODE_POINTS = 128;

    private final AuthContextProvider auth;
    private final DomainAgentSkillCacheInvalidator cache;
    private final Scheduler invalidationScheduler;

    public DomainAgentSkillCacheController(AuthContextProvider auth, DomainAgentSkillCacheInvalidator cache,
            @Qualifier("skillCacheInvalidationScheduler") Scheduler invalidationScheduler) {
        this.auth = auth;
        this.cache = cache;
        this.invalidationScheduler = invalidationScheduler;
    }

    @PostMapping("/v1/internal/domain-agent/skills/cache/invalidate")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> invalidate(@RequestBody InvalidateSkillCacheRequest request) {
        String tenantId = currentTenant();
        Set<String> skillIds = validSkillIds(request.skillIds());
        return Mono.<Void>fromRunnable(() -> skillIds.forEach(skillId -> cache.invalidate(tenantId, skillId)))
                .subscribeOn(invalidationScheduler)
                .onErrorMap(RuntimeException.class, ex -> {
                    log.warn(SystemErrorLogEntry.builder(SystemErrorCode.REDIS_WRITE_FAILED,
                                    "Skill cache invalidation was not confirmed")
                            .operation("domain-agent-skill-config.cache.invalidate")
                            .attribute("failureType", ex.getClass().getSimpleName()).build());
                    return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "Skill cache invalidation was not confirmed");
                });
    }

    private static Set<String> validSkillIds(List<?> input) {
        if (input == null) {
            throw new IllegalArgumentException("skillIds 必须为数组");
        }
        if (input.size() > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("skillIds 每批最多 " + MAX_BATCH_SIZE + " 项");
        }
        Set<String> ids = new LinkedHashSet<>();
        for (Object item : input) {
            if (item instanceof String value) {
                String id = value.trim();
                if (!id.isBlank() && !id.contains(":")
                        && id.codePointCount(0, id.length()) <= MAX_SKILL_ID_CODE_POINTS) {
                    ids.add(id);
                }
            }
        }
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个有效 skillId");
        }
        return ids;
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
