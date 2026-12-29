/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;

import org.springframework.aop.support.AopUtils;

import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** 一个 Bean 一个 FIFO 队列。禁止在提交线程执行处理器或等待空位。 */
final class HookWorker implements AutoCloseable {
    private static final int FAILURE_LIMIT = 3;
    private static final long COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(60);
    private final ChatFlowHook hook;
    private final Map<Class<?>, Circuit> circuits;
    private final HookDiagnostics diagnostics;
    private final ThreadPoolExecutor executor;
    private final long maxWaitNanos;
    private final LongSupplier clock;

    HookWorker(ChatFlowHook hook, int index, int capacity, long maxWaitNanos, ClassLoader loader, LongSupplier clock) {
        this.hook = hook;
        this.clock = clock;
        this.maxWaitNanos = maxWaitNanos;
        Class<?> target = AopUtils.getTargetClass(hook);
        this.circuits = circuitsFor(target);
        this.diagnostics = new HookDiagnostics(target.getName() + "#" + index);
        var factory = new HookThreadFactory("chat-flow-hook-" + index, loader, diagnostics);
        executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity),
                factory, (task, pool) -> diagnostics.dropped(HookDiagnostics.Reason.QUEUE_REJECTED));
    }

    private static Map<Class<?>, Circuit> circuitsFor(Class<?> target) {
        // 不主动加载代理目标。无法分辨默认空方法时，按回调隔离，避免空调用重置其他回调的熔断。
        boolean opaque = Modifier.isAbstract(target.getModifiers()) || Proxy.isProxyClass(target)
                || !ChatFlowHook.class.isAssignableFrom(target);
        Circuit shared = opaque ? null : new Circuit();
        Map<Class<?>, Circuit> circuits = new HashMap<>();
        for (var method : ChatFlowHook.class.getDeclaredMethods()) {
            if (!method.isDefault()) {
                continue;
            }
            if (opaque || AopUtils.getMostSpecificMethod(method, target).getDeclaringClass() != ChatFlowHook.class) {
                circuits.put(method.getParameterTypes()[0], opaque ? new Circuit() : shared);
            }
        }
        return Map.copyOf(circuits);
    }

    void offer(Class<?> eventType, Consumer<ChatFlowHook> invocation) {
        Circuit circuit = circuits.get(eventType);
        if (circuit == null) {
            return;
        }
        long submitted = clock.getAsLong();
        if (skipDuringCooldown(circuit, submitted)) {
            return;
        }
        try {
            executor.execute(() -> invoke(circuit, submitted, invocation));
        } catch (RuntimeException ignored) {
            diagnostics.dropped(HookDiagnostics.Reason.SUBMIT_FAILED);
        }
    }

    private boolean skipDuringCooldown(Circuit circuit, long submitted) {
        if (!circuit.isOpen(submitted)) {
            return false;
        }
        diagnostics.dropped(HookDiagnostics.Reason.CIRCUIT_OPEN);
        return true;
    }

    private void invoke(Circuit circuit, long submitted, Consumer<ChatFlowHook> invocation) {
        // 以入队时间复核，熔断前积压的请求不能成为冷却后的探测。
        if (skipDuringCooldown(circuit, submitted)) {
            return;
        }
        if (clock.getAsLong() - submitted >= maxWaitNanos) {
            diagnostics.dropped(HookDiagnostics.Reason.QUEUE_EXPIRED);
            return;
        }
        try {
            invocation.accept(hook);
        } catch (LinkageError | ServiceConfigurationError failure) {
            circuit.loadingFailed(clock.getAsLong());
            diagnostics.dropped(failure instanceof ServiceConfigurationError
                    ? HookDiagnostics.Reason.SERVICE_CONFIGURATION_ERROR : HookDiagnostics.Reason.LINKAGE_ERROR);
            return;
        } catch (RuntimeException failure) {
            diagnostics.dropped(HookDiagnostics.Reason.HANDLER_FAILED);
        }
        circuit.reset();
    }

    void report() {
        diagnostics.report();
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    // 仅本处理器的工作线程修改熔断状态，提交线程只读开关以快速跳过。
    private static final class Circuit {
        private volatile Long openedAt;
        private int consecutiveFailures;

        boolean isOpen(long submitted) {
            Long opened = openedAt;
            return opened != null && submitted - opened < COOLDOWN_NANOS;
        }

        void loadingFailed(long now) {
            if (openedAt != null || ++consecutiveFailures >= FAILURE_LIMIT) {
                openedAt = now;
            }
        }

        void reset() {
            consecutiveFailures = 0;
            openedAt = null;
        }
    }
}
