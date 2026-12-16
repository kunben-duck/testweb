/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.application.integration.identity.VerifiedWorkbenchIdentity;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.integration.workbench.TaskOwnerNameProvider;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository.Link;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskLive;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskQueries;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskSessions;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.nio.charset.StandardCharsets;

class WorkbenchQueryHttpTest {
    private final UserContext u = new UserContext("tenant", "member", "Member");
    private final WorkbenchTaskQueries queries = mock(WorkbenchTaskQueries.class);
    private final WorkbenchTaskSessions sessions = mock(WorkbenchTaskSessions.class);
    private final WorkbenchTaskLive live = mock(WorkbenchTaskLive.class);
    private final AuthContextProvider identity = mock(AuthContextProvider.class);
    private final WorkbenchTaskController controller = new WorkbenchTaskController(queries, sessions, new WorkbenchIdentityTrust(identity), live);
    private final WebTestClient http = WebTestClient.bindToController(controller).build();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void resolvesOnlyTheOwnerOncePerPageAndRefreshesTheNameOnDetail() {
        when(identity.resolve()).thenReturn(u);
        var names = mock(TaskOwnerNameProvider.class, CALLS_REAL_METHODS);
        controller.setTaskOwnerNameProvider(names);
        when(names.resolveName("owner-1", "原名")).thenReturn("新姓名", "再次改名");
        var detail = json.createObjectNode().put("taskId", "T");
        detail.putObject("owner").put("id", "owner-1").put("name", "原名");
        detail.putObject("creator").put("id", "owner-1").put("name", "创建人");
        var page = json.createObjectNode().put("nextCursor", "cursor");
        page.putArray("items").add(detail.deepCopy()).add(detail.deepCopy().put("taskId", "T2"));
        when(queries.list(eq(u), anyMap(), eq(50))).thenReturn(page);
        when(queries.detail(u, "T", "taskProcess")).thenReturn(detail);

        http.get().uri("/v1/chat/tasks").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items[0].owner.name").isEqualTo("新姓名")
                .jsonPath("$.items[1].owner.name").isEqualTo("新姓名")
                .jsonPath("$.nextCursor").isEqualTo("cursor");
        verify(names).resolveName("owner-1", "原名");
        verify(names).forQuery(u, java.util.Set.of("owner-1"));
        http.get().uri("/v1/chat/tasks/T?include=taskProcess").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.owner.id").isEqualTo("owner-1")
                .jsonPath("$.owner.name").isEqualTo("再次改名")
                .jsonPath("$.creator.name").isEqualTo("创建人");
        verify(names, times(2)).resolveName("owner-1", "原名");
    }

    @Test
    void missingOrFailedLookupsKeepEachTasksStoredName() {
        when(identity.resolve()).thenReturn(u);
        controller.setTaskOwnerNameProvider((id, original) -> switch (id) {
            case "u1" -> null;
            case "u2" -> "  ";
            case "u3" -> throw new IllegalStateException("unavailable");
            default -> "最新姓名";
        });
        var page = json.createObjectNode();
        var items = page.putArray("items");
        items.addObject().putObject("owner").put("id", "u1").put("name", "原名一");
        items.addObject().putObject("owner").put("id", "u1").put("name", "原名二");
        items.addObject().putObject("owner").put("id", "u2").put("name", "原名三");
        items.addObject().putObject("owner").put("id", "u3").put("name", "原名四");
        items.addObject().putObject("owner").put("id", "u4").put("name", "原名五");
        when(queries.list(eq(u), anyMap(), eq(50))).thenReturn(page);
        http.get().uri("/v1/chat/tasks").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items[*].owner.name").isEqualTo(
                        java.util.List.of("原名一", "原名二", "原名三", "原名四", "最新姓名"));
    }

    @Test
    void reactiveReadsUseOnlyTheVerifiedSubscriberContext() {
        var reactiveProvider = mock(VerifiedWorkbenchIdentity.class);
        var trust = new WorkbenchIdentityTrust(reactiveProvider, mock(ReactiveWebApplicationContext.class));
        var reactive = new WorkbenchTaskController(queries, sessions, trust, live);
        when(reactiveProvider.resolveReactive()).thenReturn(Mono.deferContextual(ctx ->
                Mono.justOrEmpty(ctx.<UserContext>getOrEmpty(UserContext.class))));
        WebTestClient.bindToController(reactive).build().get().uri("/v1/chat/tasks/T").exchange()
                .expectStatus().isUnauthorized();
        verifyNoInteractions(queries);
        when(queries.detail(u, "T", null)).thenReturn(json.createObjectNode().put("taskId", "T"));
        WebTestClient.bindToController(reactive).webFilter((exchange, chain) ->
                chain.filter(exchange).contextWrite(ctx -> ctx.put(UserContext.class, u))).build()
                .get().uri("/v1/chat/tasks/T").exchange().expectStatus().isOk().expectBody().jsonPath("$.taskId").isEqualTo("T");
        verify(reactiveProvider, never()).resolve();
        verify(queries).detail(u, "T", null);
    }

    @Test
    void servletStackAlsoStreamsNamedFramesAndIds() throws Exception {
        when(identity.resolve()).thenReturn(u);
        var topic = new WorkbenchTaskLive.Topic("T", null);
        var frame = json.createObjectNode().put("type", "task-event").put("offset", "2").put("topicId", topic.id());
        when(live.follow(u, topic, 1)).thenReturn(Flux.just(new WorkbenchTaskLive.Delivery(frame)));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        var result = mvc.perform(get("/v1/chat/tasks/T/events/stream").param("scope", "TASK").param("afterSeq", "1")
                .accept(MediaType.TEXT_EVENT_STREAM)).andReturn();
        for (int i = 0; i < 2 && result.getRequest().isAsyncStarted(); i++) {
            result.getAsyncResult(3000);
            result = mvc.perform(asyncDispatch(result)).andReturn();
        }
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).contains("id:2", "event:task-event", "data:");
    }
    @Test
    void httpFeedRequiresDecimalCursorAndReportsScopeOnGap() {
        when(identity.resolve()).thenReturn(u);
        http.get().uri("/v1/chat/tasks/T/events").exchange().expectStatus().isBadRequest();
        http.get().uri("/v1/chat/tasks/T/events?afterFeedSeq=1e3").exchange().expectStatus().isBadRequest();
        when(queries.events(u, "T", null, 2, 50)).thenThrow(new WorkbenchTaskFault(410, "TASK_REFRESH_REQUIRED"));
        http.get().uri("/v1/chat/tasks/T/events?afterFeedSeq=2").exchange().expectStatus().isEqualTo(410)
                .expectBody().jsonPath("$.scope").isEqualTo("TASK");
    }

    @Test
    void sseHonorsLastEventIdAndSignalsExpiredReplayWithoutAdvancingTheCursor() {
        when(identity.resolve()).thenReturn(u);
        var topic = new WorkbenchTaskLive.Topic("T", "s1");
        var frame = json.createObjectNode().put("offset", "4").put("type", "task-event").put("topicId", topic.id());
        frame.putObject("details").putObject("event").put("kind", "STEP_OUTPUT").put("outputSeq", "4").put("refresh", true);
        when(live.follow(u, topic, 3)).thenReturn(Flux.concat(Flux.just(new WorkbenchTaskLive.Delivery(frame)),
                Flux.error(new WorkbenchTaskFault(410, "TASK_REFRESH_REQUIRED"))));
        var bytes = http.get().uri("/v1/chat/tasks/T/events/stream?scope=STEP&stepId=s1&afterSeq=999")
                .header("Last-Event-ID", "3").accept(MediaType.TEXT_EVENT_STREAM).exchange().expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM).expectBody().returnResult().getResponseBody();
        var sse = new String(bytes, StandardCharsets.UTF_8);
        assertThat(sse).contains("id:4", "event:task-event", "event:refresh-required", "\"scope\":\"STEP\"")
                .doesNotContain("id:5", "visibleUserIds", "activeCards");
        verify(live).authorize(u, topic, 3);
    }

    @Test
    void preflightGapIsHttpGoneAndRevokedStreamEndsWithoutMoreData() {
        when(identity.resolve()).thenReturn(u);
        var topic = new WorkbenchTaskLive.Topic("T", null);
        doThrow(new WorkbenchTaskFault(410, "TASK_REFRESH_REQUIRED")).when(live).authorize(u, topic, 99);
        doThrow(new WorkbenchTaskFault(404, "TASK_RESOURCE_NOT_FOUND")).when(live).authorize(u, topic, 98);
        http.get().uri("/v1/chat/tasks/T/events/stream?scope=TASK&afterSeq=98").accept(MediaType.TEXT_EVENT_STREAM)
                .exchange().expectStatus().isNotFound();
        http.get().uri("/v1/chat/tasks/T/events/stream?scope=TASK&afterSeq=99").accept(MediaType.TEXT_EVENT_STREAM)
                .exchange().expectStatus().isEqualTo(410).expectBody().jsonPath("$.scope").isEqualTo("TASK");
        when(live.follow(u, topic, 1)).thenReturn(Flux.error(new WorkbenchTaskFault(404, "TASK_RESOURCE_NOT_FOUND")));
        http.get().uri("/v1/chat/tasks/T/events/stream?scope=TASK&afterSeq=1").accept(MediaType.TEXT_EVENT_STREAM)
                .exchange().expectStatus().isOk().expectBody().isEmpty();
    }

    @Test
    void readRequiresUserAndOnlyPluralSessionControlIsExposed() {
        http.get().uri("/v1/chat/tasks/T").exchange().expectStatus().isUnauthorized();
        when(identity.resolve()).thenReturn(u);
        var link = new Link("private", "T", "PERSONAL");
        when(sessions.open(u, "T", "r")).thenReturn(new WorkbenchTaskSessions.OpenResult(true, link),
                new WorkbenchTaskSessions.OpenResult(false, link));
        for (int status : new int[]{201, 200}) {
            http.post().uri("/v1/chat/tasks/T/sessions").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"requestId\":\"r\"}").exchange().expectStatus().isEqualTo(status)
                    .expectBody().jsonPath("$.sessionId").isEqualTo("private").jsonPath("$.created").doesNotExist();
        }
        http.post().uri("/v1/chat/tasks/T/session").exchange().expectStatus().isNotFound();
        http.post().uri("/v1/chat/tasks/T/actions").exchange().expectStatus().isNotFound();
        http.delete().uri("/v1/chat/tasks/T").exchange().expectStatus().isEqualTo(405);
        verifyNoInteractions(queries);
    }
}
