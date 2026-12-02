/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.identity;

import com.huawei.it.ex.one.domain.auth.UserContext;

import reactor.core.publisher.Mono;

/**
 * Optional reactive identity lookup on the same provider selected by chat.
 * Ordinary providers only need {@link AuthContextProvider#resolve()}. If this extension
 * is used, WebFlux workbench requests and WebSocket handshakes resolve the subscriber's
 * user via {@link #resolveReactive()} without falling back to a synchronous identity.
 */
public interface VerifiedWorkbenchIdentity extends AuthContextProvider {
    /** Reactive adapters resolve the subscriber's authenticated user, never a shared thread-local. */
    default Mono<UserContext> resolveReactive() { return Mono.empty(); }
}
