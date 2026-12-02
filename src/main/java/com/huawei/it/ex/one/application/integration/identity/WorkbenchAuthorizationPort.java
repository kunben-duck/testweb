/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.identity;

import com.huawei.it.ex.one.domain.auth.UserContext;

import java.util.Optional;

/** Authorizes issuing a CHAT creation credential; machine ingress is tenant-scoped by the gateway. */
public interface WorkbenchAuthorizationPort {
    record CreationScope(UserContext user, String session, String run, String agent, String skill) { }

    /** Authorize this exact server-side Run and outbound agent/skill. No ambient HTTP identity on the chat worker. */
    default Optional<String> creationApp(CreationScope scope) { return Optional.empty(); }
}
