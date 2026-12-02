/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.identity;

import com.huawei.it.ex.one.domain.auth.UserContext;

import reactor.core.publisher.Mono;

/**
 * Contract for the chat provider that authenticates users for both chat and workbench.
 * Select this implementation as the sole or primary {@link AuthContextProvider}; registering
 * a second, workbench-only bean does not attest the identity captured by chat.
 *
 * <p>{@link #resolve()} must return the current authenticated chat user or fail, including
 * at ordinary chat HTTP ingress. Never infer tenancy from a client header or fall back to
 * a development user. WebFlux workbench HTTP/SSE and WebSocket also require
 * {@link #resolveReactive()} to read the same identity from the authenticated subscriber context.</p>
 */
public interface VerifiedWorkbenchIdentity extends AuthContextProvider {
    /** Reactive adapters resolve the subscriber's authenticated user, never a shared thread-local. */
    default Mono<UserContext> resolveReactive() { return Mono.empty(); }
}
