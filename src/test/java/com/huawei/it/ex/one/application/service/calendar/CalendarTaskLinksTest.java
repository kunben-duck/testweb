/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.huawei.it.ex.one.infrastructure.persistence.CalendarTaskLinkMapper;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

class CalendarTaskLinksTest {
    @Test
    void contributionUsesOriginalTaskIdentityInEveryChannelAndIgnoresOrdinaryTasks() {
        var events = mock(ApplicationEventPublisher.class);
        var links = new CalendarTaskLinks(events);
        var detail = JsonNodeFactory.instance.objectNode();
        links.contribute(Map.of("create_request_id", "plain"), detail);
        links.contribute(Map.of("create_request_id", "trg_custom_business_request"), detail);
        verifyNoInteractions(events);
        assertThat(detail.isEmpty()).isTrue();
        for (var channel : new String[]{"CHAT", "EXTERNAL", "SCHEDULED", "AGENT"}) {
            detail.put("channel", channel);
            links.contribute(Map.of("task_id", channel, "create_request_id", CalendarTriggerId.create(),
                    "channel", channel, "owner_id", "user-a", "responsible_agent_id", "agent-b"), detail);
            verify(events).publishEvent(new CalendarTaskLinks.Created(channel));
            assertThat(detail.path("initialOwnerId").asText()).isEqualTo("user-a");
            assertThat(detail.path("initialAgentId").asText()).isEqualTo("agent-b");
            assertThat(detail.size()).isEqualTo(3);
        }
    }

    @Test
    void bothLinkPathsRequireExactlyTheSameCommittedTenantAppTriggerAndCreationEvidence() throws Exception {
        Path path = Path.of("src/main/resources/mapper/persistence/CalendarTaskLinkMapper.opengauss.xml");
        var config = new Configuration();
        try (var xml = Files.newInputStream(path)) {
            new XMLMapperBuilder(xml, config, path.toString(), config.getSqlFragments()).parse();
        }
        var statement = config.getMappedStatement(CalendarTaskLinkMapper.class.getName() + ".reconcile");
        var sql = statement.getBoundSql(null).getSql().replaceAll("\\s+", " ");
        var byCreatedTask = statement.getBoundSql("T").getSql().replaceAll("\\s+", " ");
        assertThat(byCreatedTask).contains("AND t.task_id = ?").doesNotContain("channel");
        assertThat(sql).isEqualTo(byCreatedTask.replace(" AND t.task_id = ?", ""));
        assertThat(sql).contains("t.tenant_id = a.tenant_id AND t.app_id = a.app_id", "t.create_request_id = a.trigger_id",
                "c.action = 'CREATE'", "c.outcome = 'APPLIED'", "'initialOwnerId' = a.dispatch_owner_id",
                "'initialAgentId' = a.dispatch_agent_id", "a.task_id IS NULL AND a.run_id IS NOT NULL", "LIMIT 64",
                "CASE WHEN c.authorized THEN c.task_id ELSE NULL END", "TASK_OWNERSHIP_CONFLICT",
                "lease_version = a.lease_version + 1");
        assertThat(sql).doesNotContain("t.owner_id", "t.responsible_agent_id", "channel", "answer");
    }
}
