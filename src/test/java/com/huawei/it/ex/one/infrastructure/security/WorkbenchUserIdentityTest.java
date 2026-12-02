/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.application.integration.identity.VerifiedWorkbenchIdentity;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.domain.auth.UserContext;

import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class WorkbenchUserIdentityTest {
    @Test
    void unselectedVerifiedBeanCannotEndorseThePlaceholderUsedByChat() {
        try (var context = providers(false, () -> { throw new AssertionError("Unselected provider called"); })) {
            var chat = context.getBean(AuthContextProvider.class);
            var trust = context.getBean(WorkbenchIdentityTrust.class);

            assertThat(chat).isInstanceOf(ApplicationAuthContextProvider.class);
            assertThat(chat.resolve().tenantId()).isEqualTo("1111");
            assertThat(trust.verified()).isFalse();
            assertThatThrownBy(trust::requireUser).isInstanceOf(WorkbenchTaskFault.class)
                    .hasMessage("VERIFIED_USER_IDENTITY_REQUIRED");
            assertThatThrownBy(() -> trust.requireUserReactive().block()).isInstanceOf(WorkbenchTaskFault.class)
                    .hasMessage("VERIFIED_USER_IDENTITY_REQUIRED");
        }
    }

    @Test
    void primaryChatProviderSuppliesBothIngressModesWithoutReactiveFallback() {
        var requestUser = new UserContext("tenant-a", "user", "User");
        VerifiedWorkbenchIdentity authenticated = new VerifiedWorkbenchIdentity() {
            public UserContext resolve() { return requestUser; }
            public Mono<UserContext> resolveReactive() {
                return Mono.deferContextual(ctx -> Mono.justOrEmpty(ctx.<UserContext>getOrEmpty(UserContext.class)));
            }
        };
        try (var context = providers(true, authenticated)) {
            var chat = context.getBean(AuthContextProvider.class);
            var trust = context.getBean(WorkbenchIdentityTrust.class);

            assertThat(chat).isSameAs(authenticated);
            assertThat(trust.captureUser().block()).isSameAs(chat.resolve());
            var capture = trust.requireUserReactive();
            var otherTenant = new UserContext("tenant-b", "user", "User");
            assertThat(capture.contextWrite(ctx -> ctx.put(UserContext.class, requestUser)).block()).isSameAs(requestUser);
            assertThat(capture.contextWrite(ctx -> ctx.put(UserContext.class, otherTenant)).block()).isSameAs(otherTenant);
            assertThatThrownBy(capture::block).isInstanceOf(WorkbenchTaskFault.class)
                    .hasMessage("VERIFIED_USER_IDENTITY_REQUIRED");
        }
    }

    private AnnotationConfigApplicationContext providers(boolean selectVerified, VerifiedWorkbenchIdentity verified) {
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(ApplicationAuthContextProvider.class, bean -> bean.setPrimary(!selectVerified));
        context.registerBean(VerifiedWorkbenchIdentity.class, () -> verified, bean -> bean.setPrimary(selectVerified));
        context.register(WorkbenchIdentityTrust.class);
        context.refresh();
        return context;
    }
}
