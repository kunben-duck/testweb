/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.service.calendar.CalendarRegistrationAuthority;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarProperties;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarRegistration;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarService;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarStore;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryCursor;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.security.ApplicationAuthContextProvider;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;
import java.util.Set;

class WorkbenchCalendarHttpTest {
    private static final String USER_PATH = "/v1/chat/calendars";
    private static final String REGISTER = "/v1/internal/calendars/cal/activities";
    private static final String BODY = "{\"requestId\":\"r\",\"activities\":[]}";
    private final ObjectMapper json = new ObjectMapper();
    private final WorkbenchInternalTaskController.Input input = new WorkbenchInternalTaskController.Input(json, new WorkbenchProperties());
    private final WorkbenchCalendarRegistration registration = mock(WorkbenchCalendarRegistration.class);
    private final WorkbenchCalendarService calendars = mock(WorkbenchCalendarService.class);
    private final AuthContextProvider provider = mock(AuthContextProvider.class);
    private final UserContext user = new UserContext("tenant", "user", "User");
    private final CalendarRegistrationAuthority.Grant grant = new CalendarRegistrationAuthority.Grant(
            "cal", "tenant", "finance", "user", "ref", "agent", null, Set.of("agent"));

    @Test
    void userApiUsesCurrentLoginAndDisallowsAnonymousIncludingLocalPlaceholder() {
        var web = users(provider);
        web.get().uri(USER_PATH).header("X-User-Id", "pretend").exchange().expectStatus().isUnauthorized();
        users(new ApplicationAuthContextProvider()).get().uri(USER_PATH).exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(calendars);
        when(provider.resolve()).thenReturn(user);
        var card = json.createObjectNode().put("calendarId", "cal").put("calendarname", "tax");
        when(calendars.create(eq(user), any())).thenReturn(card);
        web.post().uri(USER_PATH).contentType(MediaType.APPLICATION_JSON).bodyValue("{\"calendarname\":\"tax\"}")
                .exchange().expectStatus().isCreated().expectBody().jsonPath("$.calendarname").isEqualTo("tax");
        when(calendars.reminders(user, "cal", 50, null)).thenReturn(json.createObjectNode().putNull("nextCursor"));
        web.get().uri(USER_PATH + "/cal/activities").exchange().expectStatus().isOk();
        verify(calendars).reminders(user, "cal", 50, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"limit=", "limit=NaN", "limit=1.5", "limit=-1", "limit=01", "limit=0", "limit=1&limit=1",
            "cursor=", "cursor=a&cursor=b", "participant=user"})
    void rejectsAmbiguousOrUnsupportedQueryArguments(String query) {
        when(provider.resolve()).thenReturn(user);
        users(provider).get().uri(USER_PATH + "/cal/activities?" + query).exchange().expectStatus().isBadRequest();
        verifyNoInteractions(calendars);
    }

    @Test
    void machineRouteFailsClosedAndUsesStrictBoundedJson() {
        var web = machine(Optional.empty());
        postBody(web, BODY).expectStatus().isForbidden();
        postBody(web, "{\"requestId\":\"r\",\"requestId\":\"r\",\"activities\":[]}").expectStatus().isBadRequest();
        postBody(web, BODY + "{}").expectStatus().isBadRequest();
        postBody(web, BODY.replace("[]", "[],\"arrangerId\":\"u\"")).expectStatus().isBadRequest();
        var limits = new WorkbenchProperties();
        limits.setMaxBatchBytes(16);
        var small = WebTestClient.bindToController(new WorkbenchReactiveInternalCalendarController(
                new WorkbenchInternalTaskController.Input(json, limits), Optional.empty(), registration)).build();
        postBody(small, BODY).expectStatus().isEqualTo(413);
        verifyNoInteractions(registration);
    }

    @Test
    void servletAndReactiveControllersPreserveAuthorizationAndReplayStatus() throws Exception {
        CalendarRegistrationAuthority auth = (calendarId, requestId) ->
                "cal".equals(calendarId) && "r".equals(requestId) ? Mono.just(grant) : Mono.empty();
        var mvc = MockMvcBuilders.standaloneSetup(new WorkbenchInternalCalendarController(input, Optional.of(auth), registration))
                .build();
        var ack = json.createObjectNode().put("calendarId", "cal");
        when(registration.register(eq("cal"), any(), eq(grant))).thenReturn(new WorkbenchCalendarRegistration.Result(true, ack))
                .thenReturn(new WorkbenchCalendarRegistration.Result(false, ack));
        var async = mvc.perform(post(REGISTER).contentType(MediaType.APPLICATION_JSON).content(BODY)).andReturn();
        assertThat(mvc.perform(asyncDispatch(async)).andReturn().getResponse().getStatus()).isEqualTo(201);
        postBody(machine(Optional.of(auth)), BODY).expectStatus().isOk().expectBody().jsonPath("$.calendarId").isEqualTo("cal");
        postBody(machine(Optional.of(auth)), BODY.replace("\"r\"", "\"other\"")).expectStatus().isForbidden();
    }

    @Test
    void neitherApplicationStackPartiallyEnablesCalendar() {
        var servlet = new WebApplicationContextRunner().withUserConfiguration(CalendarApi.class);
        var reactive = new ReactiveWebApplicationContextRunner().withUserConfiguration(CalendarApi.class);
        for (boolean workbench : new boolean[]{true, false}) {
            for (boolean calendar : new boolean[]{true, false}) {
                var flags = new String[]{"financeex.workbench.enabled=" + workbench, "financeex.workbench.calendar.enabled=" + calendar};
                boolean enabled = workbench && calendar;
                servlet.withPropertyValues(flags).run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBeansOfType(WorkbenchCalendarController.class)).hasSize(enabled ? 1 : 0);
                    assertThat(ctx.getBeansOfType(WorkbenchInternalCalendarController.class)).hasSize(enabled ? 1 : 0);
                    assertThat(ctx.getBeansOfType(WorkbenchReactiveInternalCalendarController.class)).isEmpty();
                    assertThat(ctx.getBeansOfType(WorkbenchCalendarService.class)).hasSize(enabled ? 1 : 0);
                    assertThat(ctx.getBeansOfType(WorkbenchCalendarRegistration.class)).hasSize(enabled ? 1 : 0);
                });
                reactive.withPropertyValues(flags).run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBeansOfType(WorkbenchReactiveInternalCalendarController.class)).hasSize(enabled ? 1 : 0);
                    assertThat(ctx.getBeansOfType(WorkbenchInternalCalendarController.class)).isEmpty();
                });
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Import({WorkbenchCalendarService.class, WorkbenchCalendarRegistration.class, WorkbenchCalendarController.class,
            WorkbenchInternalCalendarController.class, WorkbenchReactiveInternalCalendarController.class,
            WorkbenchIdentityTrust.class, WorkbenchQueryCursor.class, WorkbenchTaskJson.class, WorkbenchProperties.class,
            WorkbenchCalendarProperties.class, ObjectMapper.class, WorkbenchInternalTaskController.Input.class})
    static class CalendarApi {
        @org.springframework.context.annotation.Bean
        WorkbenchCalendarStore store() { return mock(WorkbenchCalendarStore.class); }
        @org.springframework.context.annotation.Bean
        AuthContextProvider auth() { return () -> null; }
    }

    private WebTestClient users(AuthContextProvider selected) {
        var controller = new WorkbenchCalendarController(calendars, new WorkbenchIdentityTrust(selected), selected);
        return WebTestClient.bindToController(controller).build();
    }

    private WebTestClient machine(Optional<CalendarRegistrationAuthority> authority) {
        return WebTestClient.bindToController(new WorkbenchReactiveInternalCalendarController(input, authority, registration)).build();
    }

    private static WebTestClient.ResponseSpec postBody(WebTestClient web, String body) {
        return web.post().uri(REGISTER).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
    }
}
