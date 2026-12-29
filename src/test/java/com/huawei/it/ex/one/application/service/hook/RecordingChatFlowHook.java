/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.integration.hook.BeforeIntentHookEvent;
import com.huawei.it.ex.one.application.integration.hook.BeforeSkillInvokeHookEvent;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.IntentRecordedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunAsyncWaitingHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunFinishedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunStartedHookEvent;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class RecordingChatFlowHook implements ChatFlowHook, AutoCloseable {
    private final LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();
    public final DefaultChatFlowHookPublisher publisher =
            new DefaultChatFlowHookPublisher(List.of(this), 16, Duration.ofSeconds(10));

    @Override public void onRunStarted(RunStartedHookEvent event) { events.add(event); }
    @Override public void onBeforeIntent(BeforeIntentHookEvent event) { events.add(event); }
    @Override public void onIntentRecorded(IntentRecordedHookEvent event) { events.add(event); }
    @Override public void onBeforeSkillInvoke(BeforeSkillInvokeHookEvent event) { events.add(event); }
    @Override public void onRunAsyncWaiting(RunAsyncWaitingHookEvent event) { events.add(event); }
    @Override public void onRunFinished(RunFinishedHookEvent event) { events.add(event); }

    public <T> T next(Class<T> type) throws InterruptedException {
        Object value = events.poll(3, TimeUnit.SECONDS);
        assertThat(value).isInstanceOf(type);
        return type.cast(value);
    }

    public void assertEmpty() {
        assertThat(events).isEmpty();
    }

    @Override public void close() { publisher.close(); }
}
