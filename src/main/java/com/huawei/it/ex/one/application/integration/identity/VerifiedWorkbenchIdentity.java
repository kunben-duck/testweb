/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.identity;

import com.huawei.it.ex.one.domain.auth.UserContext;

import reactor.core.publisher.Mono;

/** Implement on the actual enterprise identity provider, never on a fixed development identity. */
public interface VerifiedWorkbenchIdentity extends AuthContextProvider {
    /** Reactive adapters resolve the subscriber's authenticated user, never a shared thread-local. */
    default Mono<UserContext> resolveReactive() { return Mono.empty(); }
}
