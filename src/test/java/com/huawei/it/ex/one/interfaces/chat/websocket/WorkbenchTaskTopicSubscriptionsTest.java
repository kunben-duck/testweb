/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskLive;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskQueries;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskSessions;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskSignals;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatWebSocketEnvelopeDto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Sinks;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

class WorkbenchTaskTopicSubscriptionsTest {
    private static ObjectNode page(String topic, String offset, boolean more) {
        var result = new ObjectMapper().createObjectNode().put("hasMore", more);
        var items = result.putArray("items");
        if (offset != null) items.addObject().put("topicId", topic).put("offset", offset)
                .putObject("details").putObject("event").put("outputSeq", offset);
        return result;
    }

    @Test
    void preflightUsesTheCallerAndScopeWithoutFetchingOrSubscribing() {
        var user = new UserContext("tenant", "member", "Member");
        var signals = mock(WorkbenchTaskSignals.class);
        var queries = mock(WorkbenchTaskQueries.class);
        var live = new WorkbenchTaskLive(signals, queries);
        var denied = new WorkbenchTaskFault(404, "TASK_RESOURCE_NOT_FOUND");
        doThrow(denied).when(queries).checkStart(user, "T", "s1", 7);

        live.authorize(user, new WorkbenchTaskLive.Topic("T", null), 2);
        assertThatThrownBy(() -> live.authorize(user, new WorkbenchTaskLive.Topic("T", "s1"), 7)).isSameAs(denied);

        verify(queries).checkStart(user, "T", null, 2);
        verify(queries).checkStart(user, "T", "s1", 7);
        verifyNoMoreInteractions(queries);
        verifyNoInteractions(signals);
    }

    @Test
    void independentCursorsDrainWithoutHintsAndNeverSendAfterRevocation() throws Exception {
        var u = new UserContext("t", "u", "U");
        var registry = new LocalWebSocketConnectionRegistry();
        registry.register("conn", u);
        var queries = mock(WorkbenchTaskQueries.class);
        var signals = mock(WorkbenchTaskSignals.class);
        var subscriptions = new WorkbenchTaskTopicSubscriptions(new WorkbenchTaskLive(signals, queries),
                mock(WorkbenchTaskSessions.class), registry);
        String id = "task_" + "a".repeat(32);
        String state = "task:" + id;
        String step = state + ":step:s1";
        var stateHint = Sinks.many().multicast().<Long>onBackpressureBuffer();
        var stepHint = Sinks.many().multicast().<Long>onBackpressureBuffer();
        when(signals.ticks(state)).thenReturn(stateHint.asFlux());
        when(signals.ticks(step)).thenReturn(stepHint.asFlux());
        when(queries.events(u, id, null, 3, 1)).thenReturn(page(state, "4", true));
        when(queries.events(u, id, null, 4, 1)).thenReturn(page(state, "5", false));
        when(queries.events(u, id, "s1", 8, 1)).thenReturn(page(step, "9", false));
        when(queries.events(u, id, "s1", 9, 1)).thenThrow(new WorkbenchTaskFault(404, "revoked"));
        var out = new LinkedBlockingQueue<ChatWebSocketEnvelopeDto>();
        subscriptions.subscribe(new WorkbenchTaskTopicSubscriptions.Request("conn", "1", state, 3), u, out::add)
                .block(Duration.ofSeconds(3));
        assertThat(out.remove().type()).isEqualTo("reply");
        assertThat(stateHint.tryEmitNext(0L)).isEqualTo(Sinks.EmitResult.OK);
        assertThat(out.poll(3, TimeUnit.SECONDS).offset()).isEqualTo("4");
        assertThat(out.poll(3, TimeUnit.SECONDS).offset()).isEqualTo("5");
        subscriptions.subscribe(new WorkbenchTaskTopicSubscriptions.Request("conn", "2", step, 8), u, out::add)
                .block(Duration.ofSeconds(3));
        assertThat(out.remove().type()).isEqualTo("reply");
        assertThat(stepHint.tryEmitNext(0L)).isEqualTo(Sinks.EmitResult.OK);
        var frame = out.poll(3, TimeUnit.SECONDS);
        assertThat(frame.topicId()).isEqualTo(step);
        assertThat(frame.offset()).isEqualTo("9");
        assertThat(stepHint.tryEmitNext(1L)).isEqualTo(Sinks.EmitResult.OK);
        assertThat(out.poll(3, TimeUnit.SECONDS).code()).isEqualTo("TASK_SUBSCRIBE_REJECTED");
        registry.unregister("conn");
        assertThat(stepHint.currentSubscriberCount()).isZero();
        assertThat(stateHint.currentSubscriberCount()).isZero();
    }
    @Test
    void rejectsIdentityMismatchBeforeProbingTheTopic() {
        var live = mock(WorkbenchTaskLive.class);
        var sessions = mock(WorkbenchTaskSessions.class);
        var registry = new LocalWebSocketConnectionRegistry();
        registry.register("c", new UserContext("tenant", "owner", "Owner"));
        var subs = new WorkbenchTaskTopicSubscriptions(live, sessions, registry);
        var out = new LinkedBlockingQueue<ChatWebSocketEnvelopeDto>();
        subs.subscribe(new WorkbenchTaskTopicSubscriptions.Request("c", "1", "task:T", 0),
                new UserContext("other", "owner", "Owner"), out::add).block(Duration.ofSeconds(3));
        assertThat(out.remove().code()).isEqualTo("TASK_SUBSCRIBE_REJECTED");
        verify(sessions).requireVerified();
        verifyNoInteractions(live);
        registry.unregister("c");
    }

    @Test
    void initialGapOrRetiredProcessTopicNeverGetsAnAck() {
        var live = mock(WorkbenchTaskLive.class);
        var sessions = mock(WorkbenchTaskSessions.class);
        var registry = new LocalWebSocketConnectionRegistry();
        var u = new UserContext("tenant", "member", "name");
        registry.register("c", u);
        var subs = new WorkbenchTaskTopicSubscriptions(live, sessions, registry);
        var topic = new WorkbenchTaskLive.Topic("T", null);
        doThrow(new WorkbenchTaskFault(410, "TASK_REFRESH_REQUIRED")).when(live).authorize(u, topic, 3);
        var out = new LinkedBlockingQueue<ChatWebSocketEnvelopeDto>();
        subs.subscribe(new WorkbenchTaskTopicSubscriptions.Request("c", "1", topic.id(), 3), u, out::add).block();
        assertThat(out.remove().code()).isEqualTo("TASK_REFRESH_REQUIRED");
        subs.subscribe(new WorkbenchTaskTopicSubscriptions.Request("c", "2", "task:T:process", 3), u, out::add).block();
        assertThat(out.remove().code()).isEqualTo("TASK_SUBSCRIBE_REJECTED");
        verify(live, never()).follow(any(), any(), anyLong());
        registry.unregister("c");
    }
}
