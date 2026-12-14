/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.domain.auth.UserContext;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

class WorkbenchCalendarInvocationTest {
    private final WorkbenchCalendarInvocation invocation = invocation(Instant.now().plusSeconds(60));

    @Test
    void onlyTheAdmittedQueryCanCarryTheTrigger() {
        var user = invocation.user();
        var valid = request(user, "run", "skill", "question");
        assertThatThrownBy(() -> invocation.trigger(valid)).isInstanceOf(IllegalStateException.class);
        invocation.committed("session", "run", "message");
        assertThat(invocation.trigger(valid)).isEqualTo(Map.of("activityId", "activity", "triggerId", "trigger"));
        for (var other : List.of(request(user, "different", "skill", "question"),
                request(user, "run", "other-skill", "question"), request(user, "run", "skill", "other-query"),
                request(new UserContext("t", "other", "other"), "run", "skill", "question"),
                request(new UserContext("other", "42", "42"), "run", "skill", "question"))) {
            assertThatThrownBy(() -> invocation.trigger(other)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void scheduledQueryCannotCarryCookiesOrBeSubmittedTwice() {
        assertThatThrownBy(() -> new RuntimeForwardHeaders("browser", Instant.now(), invocation))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(invocation::markSubmitted).isInstanceOf(IllegalStateException.class);
        invocation.committed("session", "run", "message");
        invocation.markSubmitted();
        assertThatThrownBy(invocation::markSubmitted).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> invocation.committed("other", "run", "message"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void expiredQueryCannotStartEvenAfterAdmission() {
        var expired = invocation(Instant.EPOCH);
        expired.committed("session", "run", "message");
        assertThatThrownBy(expired::markSubmitted).isInstanceOf(IllegalStateException.class);
    }

    private static WorkbenchCalendarInvocation invocation(Instant deadline) {
        return new WorkbenchCalendarInvocation(new Claim("t", "app", "activity", "trigger", "42",
                "skill", "question", "worker", 1, deadline));
    }

    private DomainAgentRequest request(UserContext user, String run, String skill, String query) {
        return new DomainAgentRequest(user, "session", run, skill, null, query, "message", List.of(), Map.of(),
                new RuntimeForwardHeaders(null, Instant.now(), invocation));
    }
}
