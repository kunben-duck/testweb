/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import java.util.concurrent.ThreadFactory;

/** 工作线程和诊断线程共享应用加载器，不继承首次提交请求的身份上下文。 */
record HookThreadFactory(String name, ClassLoader loader, HookDiagnostics diagnostics) implements ThreadFactory {
    @Override
    public Thread newThread(Runnable task) {
        Thread worker = Thread.ofPlatform().name(name).daemon(true)
                .inheritInheritableThreadLocals(false)
                .uncaughtExceptionHandler((thread, failure) ->
                        diagnostics.dropped(HookDiagnostics.Reason.WORKER_UNCAUGHT))
                .unstarted(task);
        worker.setContextClassLoader(loader);
        return worker;
    }
}
