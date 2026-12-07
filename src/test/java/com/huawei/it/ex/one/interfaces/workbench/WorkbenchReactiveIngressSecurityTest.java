/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskCreation;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskIngress;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.buffer.PooledByteBufAllocator;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.test.web.reactive.server.WebTestClient;

class WorkbenchReactiveIngressSecurityTest {
    private final WorkbenchTaskCreation creation = mock(WorkbenchTaskCreation.class);
    private final WorkbenchTaskIngress ingress = mock(WorkbenchTaskIngress.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private WorkbenchReactiveInternalTaskController controller;
    private WebTestClient client;

    @BeforeEach
    void setup() {
        var config = new WorkbenchProperties();
        config.setMaxBatchBytes(32);
        controller = new WorkbenchReactiveInternalTaskController(new WorkbenchInternalTaskController.Input(mapper, config),
                creation, ingress);
        client = WebTestClient.bindToController(controller).build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dispatchesBothRoutesIndependentlyOfTenantHeaders(boolean sendHeaders) {
        var payload = mapper.createObjectNode().put("key", "value");
        var response = mapper.createObjectNode().put("taskId", "T");
        when(creation.create(payload)).thenReturn(new WorkbenchTaskCreation.Result(true, response),
                new WorkbenchTaskCreation.Result(false, response));
        when(ingress.sync("T", payload)).thenReturn(response);
        var create = client.post().uri("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON);
        var sync = client.post().uri("/v1/internal/tasks/T/sync").contentType(MediaType.APPLICATION_JSON);
        if (sendHeaders) {
            create.header("X-Tenant-Id", "other", "ignored");
            sync.header("X-Tenant-Id", "other", "ignored");
        }
        create.bodyValue(payload).exchange().expectStatus().isCreated().expectBody().jsonPath("$.taskId").isEqualTo("T");
        create.bodyValue(payload).exchange().expectStatus().isOk().expectBody().jsonPath("$.taskId").isEqualTo("T");
        sync.bodyValue(payload).exchange().expectStatus().isOk().expectBody().jsonPath("$.taskId").isEqualTo("T");
    }

    @Test
    void oversizedChunkedBodyIsRejectedAndPooledBuffersAreReleased() {
        var buffers = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
        var first = buffers.allocateBuffer(20).write(new byte[20]);
        var last = buffers.allocateBuffer(13).write(new byte[13]);
        var req = MockServerHttpRequest.post("/v1/internal/tasks/T/sync").body(Flux.just(first, last));
        StepVerifier.create(controller.sync("T", req))
                .expectErrorSatisfies(e -> assertThat(((WorkbenchTaskFault)e).status()).isEqualTo(413)).verify();
        assertThat(first.isAllocated()).isFalse();
        assertThat(last.isAllocated()).isFalse();
        verifyNoInteractions(creation, ingress);
    }

    @Test
    void webFluxMapsBoundedParsingErrorsWithoutCallingCreation() {
        client.post().uri("/v1/internal/tasks")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{} {}")
                .exchange().expectStatus().isBadRequest();
        client.post().uri("/v1/internal/tasks")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("x".repeat(33))
                .exchange().expectStatus().isEqualTo(413);
        verifyNoInteractions(creation, ingress);
    }
}
