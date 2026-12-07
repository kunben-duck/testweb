/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillCacheInvalidator;
import com.huawei.it.ex.one.domain.auth.UserContext;

import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.http.codec.CodecsAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.reactive.WebFluxAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.servlet.client.MockMvcWebTestClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

class SkillCacheInvalidationJsonTest {
    private static final String PATH = "/v1/internal/domain-agent/skills/cache/invalidate";
    private static final String BATCH = "{\"skillIds\":[\"A\"]}";
    private static final int BODY_LIMIT = 256 * 1024;
    private final DomainAgentSkillCacheInvalidator cache = mock(DomainAgentSkillCacheInvalidator.class);

    @Test
    void mvcChecksTheWholeBodyOnlyForInvalidation() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class, WebMvcAutoConfiguration.class))
                .withUserConfiguration(SkillCacheInvalidationJsonConfiguration.class, SkillCacheInvalidationBodyAdvice.class)
                .withBean(DomainAgentSkillCacheController.class, this::controller)
                .withBean(OtherController.class)
                .run(ctx -> {
                    var client = MockMvcWebTestClient.bindToApplicationContext(ctx).build();
                    verifyContract(client);
                    post(client, "/other", MediaType.APPLICATION_JSON, " ".repeat(BODY_LIMIT))
                            .expectStatus().isOk().expectBody(String.class).isEqualTo("A");
                });
    }

    @Test
    void webFluxChecksTheWholeBodyOnlyForInvalidation() {
        new ReactiveWebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        CodecsAutoConfiguration.class, WebFluxAutoConfiguration.class))
                .withUserConfiguration(SkillCacheInvalidationJsonConfiguration.class)
                .withBean(DomainAgentSkillCacheController.class, this::controller)
                .withBean(OtherController.class)
                .run(ctx -> verifyContract(WebTestClient.bindToApplicationContext(ctx).build()));
    }

    private DomainAgentSkillCacheController controller() {
        return new DomainAgentSkillCacheController(() -> new UserContext("tenant", "owner", "Owner"),
                cache, Schedulers.immediate());
    }

    @Test
    void servletRejectsOversizedDeclaredLengthBeforeReadingTheBody() {
        var stream = mock(InputStream.class);
        var input = new MockHttpInputMessage(stream);
        input.getHeaders().setContentLength(BODY_LIMIT + 1);
        assertRejectedBeforeDecode(input);
        verifyNoInteractions(stream);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 5})
    void servletReadsAtMostOneExtraByteEvenWithoutAnAccurateLength(long declaredLength) {
        var stream = new ByteArrayInputStream(new byte[BODY_LIMIT + 4]);
        var input = new MockHttpInputMessage(stream);
        if (declaredLength >= 0) {
            input.getHeaders().setContentLength(declaredLength);
        }
        assertRejectedBeforeDecode(input);
        assertThat(stream.available()).isEqualTo(3);
    }

    private void assertRejectedBeforeDecode(MockHttpInputMessage input) {
        var advice = new SkillCacheInvalidationBodyAdvice();
        assertThatThrownBy(() -> advice.beforeBodyRead(input, null, null, null))
                .isInstanceOfSatisfying(ResponseStatusException.class, ex ->
                        assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
    }

    private void verifyContract(WebTestClient client) {
        String padding = " ".repeat(BODY_LIMIT - BATCH.length());
        post(client, PATH, MediaType.APPLICATION_JSON, padding + " ").expectStatus().isEqualTo(413);
        verifyNoInteractions(cache);
        for (String tail : List.of("{\"skillIds\":[\"B\"]}", " 7", " garbage")) {
            post(client, PATH, MediaType.APPLICATION_JSON, tail).expectStatus().isBadRequest();
            verifyNoInteractions(cache);
        }
        post(client, PATH, MediaType.APPLICATION_JSON, padding).expectStatus().isNoContent();
        post(client, PATH, MediaType.APPLICATION_JSON, " \r\n\t").expectStatus().isNoContent();
        post(client, PATH, MediaType.valueOf("application/vnd.finex+json"), "").expectStatus().isNoContent();
        verify(cache, times(3)).invalidate("tenant", "A");
        verifyNoMoreInteractions(cache);
        post(client, "/other", MediaType.APPLICATION_JSON, BATCH).expectStatus().isOk().expectBody(String.class)
                .isEqualTo("A");
    }

    private WebTestClient.ResponseSpec post(WebTestClient client, String path, MediaType type, String tail) {
        Flux<DataBuffer> chunks = Flux.just(BATCH, tail)
                .map(s -> DefaultDataBufferFactory.sharedInstance.wrap(s.getBytes(StandardCharsets.UTF_8)));
        return client.post().uri(path).contentType(type).body(BodyInserters.fromDataBuffers(chunks)).exchange();
    }

    @TestComponent
    @RestController
    static class OtherController {
        record OtherRequest(List<String> skillIds) {}

        @PostMapping("/other")
        String first(@RequestBody OtherRequest request) {
            return request.skillIds().getFirst();
        }
    }
}
