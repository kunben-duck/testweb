/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchAgentSkills;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskAccess;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskCreation;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskIngress;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.buffer.PooledByteBufAllocator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class WorkbenchReactiveIngressSecurityTest {
    private final WorkbenchTaskCreation creation = mock(WorkbenchTaskCreation.class);
    private final WorkbenchTaskIngress ingress = mock(WorkbenchTaskIngress.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private WorkbenchReactiveInternalTaskController controller;
    private WebTestClient client;

    @BeforeEach
    void setup() {
        var config = new WorkbenchProperties();
        config.setEnabled(true);
        config.setMaxBatchBytes(32);
        var access = new WorkbenchTaskAccess(config, new WorkbenchTaskJson(mapper), new WorkbenchAgentSkills(config));
        controller = new WorkbenchReactiveInternalTaskController(new WorkbenchInternalTaskController.Input(mapper, config),
                access, creation, ingress);
        client = WebTestClient.bindToController(controller).build();
    }

    @Test
    void missingTenantDoesNotSubscribeToBody() {
        var reads = new AtomicInteger();
        var body = Flux.<DataBuffer>defer(() -> {
            reads.incrementAndGet();
            return Flux.error(new AssertionError("unexpected body read"));
        });
        var request = MockServerHttpRequest.post("/v1/internal/tasks").header("X-Task-Client", "product")
                .header("Authorization", "Bearer forged").body(body);
        StepVerifier.create(Mono.defer(() -> controller.create(request))).expectErrorMessage("INVALID_TENANT_HEADER").verify();
        StepVerifier.create(Mono.defer(() -> controller.sync("T", request))).expectErrorMessage("INVALID_TENANT_HEADER").verify();
        assertThat(reads).hasValue(0);
        verifyNoInteractions(creation, ingress);
    }

    @ParameterizedTest
    @MethodSource("com.huawei.it.ex.one.interfaces.workbench.WorkbenchTenantHeaderCases#invalidHeaders")
    void invalidTenantRejectedBeforeParsingOnBothRoutes(List<String> values) {
        for (var path : List.of("/v1/internal/tasks", "/v1/internal/tasks/T/sync")) {
            var request = client.post().uri(path).contentType(MediaType.APPLICATION_JSON);
            values.forEach(value -> request.header(WorkbenchTenantHeaderCases.HEADER, value));
            request.bodyValue("x".repeat(33)).exchange().expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.code").isEqualTo("INVALID_TENANT_HEADER");
        }
        verifyNoInteractions(creation, ingress);
    }

    @Test
    void passesEachRequestsHeaderTenantToTheWorkerOnBothRoutes() {
        when(creation.create(any(), any())).thenAnswer(i -> {
            var caller = i.<WorkbenchTaskAccess.Caller>getArgument(0);
            return new WorkbenchTaskCreation.Result(true, mapper.createObjectNode().put("tenant", caller.tenant()));
        });
        when(ingress.sync(any(), eq("T"), any())).thenAnswer(i ->
                mapper.createObjectNode().put("tenant", i.<WorkbenchTaskAccess.Caller>getArgument(0).tenant()));
        client.post().uri("/v1/internal/tasks").header(WorkbenchTenantHeaderCases.HEADER, "A-1.z_9")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.tenant").isEqualTo("A-1.z_9");
        client.post().uri("/v1/internal/tasks/T/sync").header(WorkbenchTenantHeaderCases.HEADER, "B")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.tenant").isEqualTo("B");
    }

    @Test
    void oversizedChunkedBodyIsRejectedAndPooledBuffersAreReleased() {
        var buffers = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
        var first = buffers.allocateBuffer(20).write(new byte[20]);
        var last = buffers.allocateBuffer(13).write(new byte[13]);
        var req = MockServerHttpRequest.post("/v1/internal/tasks/T/sync")
                .header(WorkbenchTenantHeaderCases.HEADER, "t").body(Flux.just(first, last));
        StepVerifier.create(controller.sync("T", req))
                .expectErrorSatisfies(e -> assertThat(((WorkbenchTaskFault)e).status()).isEqualTo(413)).verify();
        assertThat(first.isAllocated()).isFalse();
        assertThat(last.isAllocated()).isFalse();
        verifyNoInteractions(creation, ingress);
    }

    @Test
    void webFluxMapsBoundedParsingErrorsWithoutCallingCreation() {
        client.post().uri("/v1/internal/tasks").header(WorkbenchTenantHeaderCases.HEADER, "t")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{} {}")
                .exchange().expectStatus().isBadRequest();
        client.post().uri("/v1/internal/tasks").header(WorkbenchTenantHeaderCases.HEADER, "t")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("x".repeat(33))
                .exchange().expectStatus().isEqualTo(413);
        verifyNoInteractions(creation, ingress);
    }
}
