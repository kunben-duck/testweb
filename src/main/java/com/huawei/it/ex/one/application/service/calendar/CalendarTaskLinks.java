/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchCreationAuditContributor;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class CalendarTaskLinks implements WorkbenchCreationAuditContributor {
    record Created(String taskId) { }

    private final ApplicationEventPublisher events;

    public CalendarTaskLinks(ApplicationEventPublisher events) {
        this.events = events;
    }

    @Override
    public void contribute(Map<String, Object> initialTask, ObjectNode detail) {
        if (!CalendarTriggerId.matches((String) initialTask.get("create_request_id"))) {
            return;
        }
        detail.put("initialOwnerId", (String) initialTask.get("owner_id"));
        detail.put("initialAgentId", (String) initialTask.get("responsible_agent_id"));
        events.publishEvent(new Created((String) initialTask.get("task_id")));
    }
}
