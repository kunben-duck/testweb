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
import com.huawei.it.ex.one.application.integration.identity.VerifiedWorkbenchIdentity;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarProperties;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarRegistration;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarService;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarStore;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryCursor;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;
import com.huawei.it.ex.one.infrastructure.security.ApplicationAuthContextProvider;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;

class WorkbenchCalendarHttpTest {
    private static final String USER_PATH = "/v1/chat/calendars";
    private static final String REGISTER = "/v1/internal/calendars/cal/activities";
    private static final String BODY = """
            {"requestId":"r","activities":[
              {"name":"check","startTime":"2026-12-21T09:00:00+08:00","endTime":"2026-12-21T11:00:00+08:00",
               "triggerAt":"2026-12-21T09:30:00+08:00","participant":["user"],"createdBy":"registrar",
               "activityowner":"user","agentId":"agent","taskDetail":"Check the ledger."}]}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final WorkbenchInternalTaskController.Input input = new WorkbenchInternalTaskController.Input(json, new WorkbenchProperties());
    private final WorkbenchCalendarStore store = mock(WorkbenchCalendarStore.class);
    private final UserNotificationPublisher notifications = mock(UserNotificationPublisher.class);
    private final WorkbenchCalendarRegistration registration =
            new WorkbenchCalendarRegistration(store, new WorkbenchTaskJson(json), notifications);
    private final WorkbenchCalendarService calendars = mock(WorkbenchCalendarService.class);
    private final AuthContextProvider provider = mock(ApplicationAuthContextProvider.class);
    private final UserContext user = new UserContext("tenant", "user", "User");

    @Test
    void userHeaderCannotReplaceTheSharedUserContext() {
        users(provider).get().uri(USER_PATH).header("X-User-Id", "pretend").exchange()
                .expectStatus().isUnauthorized().expectBody().jsonPath("$.code").isEqualTo("VERIFIED_USER_IDENTITY_REQUIRED");
        verifyNoInteractions(calendars);
    }

    @Test
    void calendarReadsUseTheSelectedApplicationProviderOncePerRequest() {
        var web = users(provider);
        when(provider.resolve()).thenReturn(user);
        when(calendars.list(user)).thenReturn(json.createObjectNode());
        when(calendars.reminders(user, "cal", 50, null)).thenReturn(json.createObjectNode().putNull("nextCursor"));
        web.get().uri(USER_PATH).exchange().expectStatus().isOk();
        web.get().uri(USER_PATH + "/cal/activities").exchange().expectStatus().isOk();
        verify(provider, times(2)).resolve();
        verify(calendars).list(user);
        verify(calendars).reminders(user, "cal", 50, null);
    }

    @Test
    void reactiveCalendarUsesTheSameSubscriberIdentityAsTasks() {
        var reactive = mock(VerifiedWorkbenchIdentity.class);
        var identity = new WorkbenchIdentityTrust(reactive, mock(ReactiveWebApplicationContext.class));
        var web = WebTestClient.bindToController(new WorkbenchCalendarController(calendars, identity)).build();
        when(reactive.resolveReactive()).thenReturn(Mono.empty()).thenReturn(Mono.just(user));
        web.get().uri(USER_PATH).exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(calendars);
        when(calendars.list(user)).thenReturn(json.createObjectNode());
        web.get().uri(USER_PATH).exchange().expectStatus().isOk();
        verify(calendars).list(user);
        verify(reactive, never()).resolve();
    }

    @Test
    void createCalendarRequiresAppIdFromTheFrontend() {
        when(provider.resolve()).thenReturn(user);
        var codec = new WorkbenchTaskJson(json);
        var service = new WorkbenchCalendarService(store, new WorkbenchQueryCursor(codec, new WorkbenchProperties()), codec);
        var web = WebTestClient.bindToController(new WorkbenchCalendarController(
                service, new WorkbenchIdentityTrust(provider))).build();
        web.post().uri(USER_PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("calendarname", "tax"))
                .exchange().expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("INVALID_appId");
        verifyNoInteractions(store);
        web.post().uri(USER_PATH).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("calendarname", "tax", "appId", "finance"))
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.calendarname").isEqualTo("tax").jsonPath("$.calendarId").isNotEmpty()
                .jsonPath("$.appId").doesNotExist();
        verify(store).insertCalendar(argThat(row -> "finance".equals(row.get("app"))
                && "tenant".equals(row.get("tenant")) && "user".equals(row.get("user"))));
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
    void machineRouteUsesStrictBoundedJson() {
        var web = machine();
        postBody(web, "{\"requestId\":\"r\",\"requestId\":\"r\",\"activities\":[]}").expectStatus().isBadRequest();
        postBody(web, BODY + "{}").expectStatus().isBadRequest();
        postBody(web, BODY.replace("\"activities\"", "\"arrangerId\":\"u\",\"activities\"")).expectStatus().isBadRequest();
        var limits = new WorkbenchProperties();
        limits.setMaxBatchBytes(16);
        var small = WebTestClient.bindToController(new WorkbenchReactiveInternalCalendarController(
                new WorkbenchInternalTaskController.Input(json, limits), registration)).build();
        postBody(small, BODY).expectStatus().isEqualTo(413);
        verifyNoInteractions(store);
    }

    @Test
    void missingArrangerDoesNotDispatchAsTheCalendarCreator() {
        when(store.registrationCalendar(Map.of("calendarId", "cal"))).thenReturn(
                Map.of("tenant_id", "tenant", "app_id", "finance", "created_by", "creator"));
        when(store.receipt(anyMap())).thenReturn(null);
        postBody(machine(), BODY.replace("\"activityowner\":\"user\",", "")).expectStatus().isBadRequest()
                .expectBody().jsonPath("$.code").isEqualTo("INVALID_activityowner");
        verify(store, never()).insertReceipt(anyMap());
        verify(store, never()).insertActivities(anyMap());
        verifyNoInteractions(notifications);
    }

    @Test
    void servletAndReactiveRegistrationNeedNoUserContextAndShareTheReceipt() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new WorkbenchInternalCalendarController(input, registration)).build();
        when(store.registrationCalendar(Map.of("calendarId", "cal"))).thenReturn(
                Map.of("tenant_id", "tenant", "app_id", "finance", "created_by", "creator"));
        when(store.insertReceipt(anyMap())).thenReturn(1, 0);
        when(store.insertActivities(anyMap())).thenReturn(1);
        var async = mvc.perform(post(REGISTER).contentType(MediaType.APPLICATION_JSON).content(BODY)).andReturn();
        var response = mvc.perform(asyncDispatch(async)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(201);
        ArgumentCaptor<Map<String, Object>> receipt = ArgumentCaptor.captor();
        verify(store).insertReceipt(receipt.capture());
        var saved = receipt.getValue();
        assertThat(saved).containsEntry("tenant", "tenant").containsEntry("app", "finance");
        when(store.receipt(anyMap())).thenReturn(Map.of("calendar_id", saved.get("calendarId"),
                "payload_hash", saved.get("payloadHash"), "ack_json", saved.get("ackJson")));
        postBody(machine(), BODY).expectStatus().isOk().expectBody().json(response.getContentAsString());
        verify(store, times(2)).registrationCalendar(Map.of("calendarId", "cal"));
        verify(store, times(1)).insertActivities(anyMap());
        var id = json.readTree(response.getContentAsString()).at("/activities/0/activityId").textValue();
        verify(notifications, only()).publish(new UserNotificationRecipient("tenant", "user"),
                new UserNotification("activity.created", Map.of("activityId", id)));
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
        UserNotificationPublisher notifications() { return mock(UserNotificationPublisher.class); }
        @org.springframework.context.annotation.Bean
        AuthContextProvider auth() { return () -> null; }
    }

    private WebTestClient users(AuthContextProvider selected) {
        var controller = new WorkbenchCalendarController(calendars, new WorkbenchIdentityTrust(selected));
        return WebTestClient.bindToController(controller).build();
    }

    private WebTestClient machine() {
        return WebTestClient.bindToController(new WorkbenchReactiveInternalCalendarController(input, registration)).build();
    }

    private static WebTestClient.ResponseSpec postBody(WebTestClient web, String body) {
        return web.post().uri(REGISTER).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
    }
}
