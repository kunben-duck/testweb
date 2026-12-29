/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

/**
 * 聊天执行旁路。处理器只接收不可变摘要，不参与业务决策；按需要覆盖相应方法。
 * 每个实现独立异步执行，可能丢弃，不保证跨实例顺序。
 */
public interface ChatFlowHook {
    default void onRunStarted(RunStartedHookEvent event) { }

    default void onBeforeIntent(BeforeIntentHookEvent event) { }

    default void onIntentRecorded(IntentRecordedHookEvent event) { }

    /** 每次技能业务调用取得并发许可后、订阅 Runtime 业务流前采集。 */
    default void onBeforeSkillInvoke(BeforeSkillInvokeHookEvent event) { }

    default void onRunAsyncWaiting(RunAsyncWaitingHookEvent event) { }

    /** 包括 WAITING_USER；一次 Run 结束不等于整轮对话结束。 */
    default void onRunFinished(RunFinishedHookEvent event) { }
}
