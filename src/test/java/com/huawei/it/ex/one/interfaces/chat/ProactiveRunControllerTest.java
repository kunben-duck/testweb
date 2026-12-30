/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.huawei.it.ex.one.application.config.AgentRuntimeForwardCookieProperties;
import com.huawei.it.ex.one.application.service.chat.ProactiveRunApplicationService;
import com.huawei.it.ex.one.application.service.chat.ProactiveRunContext;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatRunStartResult;
import com.huawei.it.ex.one.interfaces.ApiExceptionHandler;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;

class ProactiveRunControllerTest {
    private static final String PATH = "/v1/internal/chat/proactive-runs";
    private static final String ASK = """
            {"tenantId":"t","globalUserId":"0099","skillId":"expense","query":"amount"}""";
    private final ProactiveRunApplicationService service = mock(ProactiveRunApplicationService.class);
    private final ProactiveRunController controller = new ProactiveRunController(service, new ChatRequestTranslator(),
            new RuntimeForwardHeaderExtractor(new AgentRuntimeForwardCookieProperties()), TraceContext::empty,
            new ObjectMapper());
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new ApiExceptionHandler(), new SkillCacheInvalidationBodyAdvice()).build();

    @Test
    void minimalFirstQuestionUsesExplicitOwnerAndReturnsOnlyReceiptOnBothStacks() throws Exception {
        when(service.start(any(), any(), any(), any(), any())).thenAnswer(call -> {
            UserContext target = call.getArgument(0);
            ChatCommand question = call.getArgument(2);
            ProactiveRunContext origin = call.getArgument(4);
            assertThat(target.tenantId()).isEqualTo("t");
            assertThat(target.ownerUserId()).isEqualTo("99");
            assertThat(question.sessionId()).isNull();
            assertThat(question.targetType()).isEqualTo("DOMAIN_AGENT");
            assertThat(question.targetId()).isEqualTo("expense");
            assertThat(question.message()).isEqualTo("amount");
            assertThat(origin.skillName()).isNull();
            return Mono.just(new ChatRunStartResult("r", "s", 1, Instant.now(), "topic", "q", "trace"));
        });
        String receipt = """
                {"sessionId":"s","runId":"r","status":"ACCEPTED"}""";
        var start = mvc.perform(post(PATH).contentType("application/json").content(ASK)).andReturn();
        mvc.perform(asyncDispatch(start)).andExpect(status().isAccepted()).andExpect(content().json(receipt, true));
        WebTestClient.bindToController(controller).build().post().uri(PATH)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(ASK)
                .exchange().expectStatus().isAccepted().expectBody().json(receipt, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"sessionId\":null", "\"sessionId\":\"\"", "\"interactionId\":\"x\"",
            "\"runMode\":\"NEXT\"", "\"attachments\":[]", "\"requestId\":\"x\"", "\"approved\":false",
            "\"metadata\":{\"_proactive\":{}}", "\"metadata\":{\"interactionId\":\"x\"}",
            "\"metadata\":{\"taskId\":\"x\"}", "\"metadata\":{\"session_id\":\"x\"}",
            "\"appName\":\"a\"", "\"entrance\":\"副屏\"", "\"skillId\":\"duplicate\""})
    void rejectsAllAttemptsToContinueOrOverrideBeforeAdmission(String field) throws Exception {
        mvc.perform(post(PATH).contentType("application/json").content(ASK.replace("}", "," + field + "}")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void invalidIdentityMalformedAndOversizedBodiesCannotStartAnything() throws Exception {
        for (String body : new String[]{ASK + ASK, "null", ASK.replace("0099", "9223372036854775808"),
                ASK.replace("0099", "abc"), ASK.replace("amount", " "), ASK.replace("expense", "")}) {
            mvc.perform(post(PATH).contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        mvc.perform(post(PATH).contentType("application/json").content(ASK + " ".repeat(256 * 1024)))
                .andExpect(status().isPayloadTooLarge());
        verifyNoInteractions(service);
    }

    @Test
    void noAcceptedReceiptWhenTheInitialEventIsNotCommitted() throws Exception {
        when(service.start(any(), any(), any(), any(), any()))
                .thenReturn(Mono.error(new IllegalStateException("RUN_FIRST_EVENT_TIMEOUT")));
        var result = mvc.perform(post(PATH).contentType("application/json").content(ASK)).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isServiceUnavailable());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUN_RATE_LIMITED", "PROACTIVE_RUN_CONCURRENCY_EXCEEDED", "TENANT_RUN_CONCURRENCY_EXCEEDED"})
    void admissionRejectionsReturn429OnBothStacks(String reason) throws Exception {
        when(service.start(any(), any(), any(), any(), any()))
                .thenReturn(Mono.error(new IllegalStateException(reason + ": busy")));
        var result = mvc.perform(post(PATH).contentType("application/json").content(ASK)).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isTooManyRequests())
                .andExpect(content().json("{\"code\":\"RUN_LIMITED\"}"));
        WebTestClient.bindToController(controller).build().post().uri(PATH)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(ASK)
                .exchange().expectStatus().isEqualTo(429).expectBody().jsonPath("$.code").isEqualTo("RUN_LIMITED");
    }
}
