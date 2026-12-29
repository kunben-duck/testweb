/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import com.huawei.it.ex.one.application.config.ChatFlowHookConfiguration;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.integration.hook.RunStartedHookEvent;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;

import jakarta.validation.Validation;

import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 通过 Boot PropertiesLauncher 启动，只装配钩子配置，不启动业务服务。 */
public final class HookExecutableJarProbe implements ChatFlowHook {
    private final InheritableThreadLocal<String> request = new InheritableThreadLocal<>();
    private final CompletableFuture<String> result = new CompletableFuture<>();

    public static void main(String[] args) throws Exception {
        var probe = new HookExecutableJarProbe();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("probe",
                    Map.of("financeex.chat-flow-hook.enabled", "true")));
            context.registerBean(ChatFlowHook.class, () -> probe);
            context.register(ChatFlowHookConfiguration.class);
            context.refresh();
            Instant now = Instant.now();
            probe.request.set("private");
            context.getBean(ChatFlowHookPublisher.class).runStarted(new ChatRun(
                    "run", "tenant", "user", "session", ChatRunStatus.RUNNING, "DOMAIN_AGENT",
                    "skill", "domain-agent", null, null, null, null, now, null, Map.of(), now, now));
            System.out.println(probe.result.get(5, TimeUnit.SECONDS));
        } finally {
            probe.request.remove();
        }
    }

    @Override
    public void onRunStarted(RunStartedHookEvent event) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            if (loader == ClassLoader.getSystemClassLoader() || loader != ChatRun.class.getClassLoader()
                    || loader.getResource("application.yml") == null || loader.loadClass(ChatRun.class.getName()) != ChatRun.class
                    || request.get() != null) {
                throw new IllegalStateException("Unexpected hook class loader, resource or inherited context");
            }
            result.complete("Hook JAR probe passed: " + loader.getClass().getName()
                    + ", " + factory.getValidator().getClass().getName());
        } catch (Exception | LinkageError failure) {
            result.completeExceptionally(failure);
        }
    }
}
