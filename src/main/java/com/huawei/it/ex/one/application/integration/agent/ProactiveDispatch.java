/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.agent;

import reactor.util.context.ContextView;

/** Subscription-local dispatch facts, never sourced from or forwarded in business metadata. */
public final class ProactiveDispatch {
    private final String runId;
    private volatile Target last;

    public ProactiveDispatch(String runId) {
        this.runId = runId;
    }

    public static ProactiveDispatch current(ContextView context, String runId) {
        ProactiveDispatch dispatch = context.getOrDefault(ProactiveDispatch.class, null);
        return dispatch != null && dispatch.runId.equals(runId) ? dispatch : null;
    }

    public void submitted(String skillId, boolean domainAgent) {
        last = new Target(skillId, domainAgent);
    }

    public Target last() {
        return last;
    }

    public record Target(String skillId, boolean domainAgent) { }
}
