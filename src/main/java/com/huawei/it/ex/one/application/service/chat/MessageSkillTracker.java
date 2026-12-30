/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.application.integration.agent.MessageSkillContext;
import com.huawei.it.ex.one.application.integration.agent.ProactiveDispatch;

import java.util.concurrent.atomic.AtomicReference;

/** 单个run内保存最后一次已提交路由对应的消息技能标识。 */
final class MessageSkillTracker {
    private final AtomicReference<String> skillId = new AtomicReference<>();
    private ProactiveDispatch dispatch;

    ProactiveDispatch trackProactive(String runId) {
        dispatch = new ProactiveDispatch(runId);
        return dispatch;
    }

    ProactiveDispatch.Target lastSubmitted() {
        return dispatch == null ? null : dispatch.last();
    }

    void replace(String nextSkillId) {
        skillId.set(MessageSkillContext.normalizeSkillId(nextSkillId));
    }

    String current() {
        return skillId.get();
    }
}
