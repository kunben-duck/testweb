/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort.MachineGrant;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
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
import reactor.util.context.Context;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

class WorkbenchReactiveIngressSecurityTest {
    private final WorkbenchTaskCreation creation = mock(WorkbenchTaskCreation.class);
    private final WorkbenchTaskIngress ingress = mock(WorkbenchTaskIngress.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private WorkbenchReactiveInternalTaskController controller;

    @BeforeEach
    void setup() {
        var config = new WorkbenchProperties();
        config.setEnabled(true);
        config.setMaxBatchBytes(32);
        var port = new WorkbenchAuthorizationPort() {
            public Optional<MachineGrant> machine() { throw new AssertionError("not a servlet request"); }
            public Mono<MachineGrant> machineReactive() {
                return Mono.deferContextual(ctx -> Mono.justOrEmpty(ctx.<MachineGrant>getOrEmpty(MachineGrant.class)));
            }
        };
        var access = new WorkbenchTaskAccess(config, new WorkbenchTaskJson(mapper), new WorkbenchAgentSkills(config),
                Optional.of(port), new WorkbenchIdentityTrust(null));
        controller = new WorkbenchReactiveInternalTaskController(new WorkbenchInternalTaskController.Input(mapper, config),
                access, creation, ingress);
    }

    private Context trusted(String tenant) {
        return Context.of(MachineGrant.class, new MachineGrant(tenant, "app", Set.of("A"), Set.of(), Set.of()));
    }

    @Test
    void anonymousOrForgedRequestCannotSubscribeToBody() {
        var reads = new AtomicInteger();
        var body = Flux.<DataBuffer>defer(() -> {
            reads.incrementAndGet();
            return Flux.error(new AssertionError("unexpected body read"));
        });
        var request = MockServerHttpRequest.post("/v1/internal/tasks").header("X-Task-Client", "product")
                .header("Authorization", "Bearer forged").body(body);
        StepVerifier.create(controller.create(request)).expectErrorSatisfies(
                e -> assertThat(((WorkbenchTaskFault)e).status()).isEqualTo(401)).verify();
        assertThat(reads).hasValue(0);
        verifyNoInteractions(creation, ingress);
    }

    @Test
    void samePublisherResolvesEachSubscribersOwnSnapshotBeforeWorkerSwitch() {
        var request = MockServerHttpRequest.post("/v1/internal/tasks")
                .body(Flux.defer(() -> MockServerHttpRequest.post("/").body("{\"tenantId\":\"forged\"}").getBody()));
        when(creation.create(any(), any())).thenAnswer(i -> {
            var caller = i.<WorkbenchTaskAccess.Caller>getArgument(0);
            return new WorkbenchTaskCreation.Result(true, mapper.createObjectNode().put("tenant", caller.tenant()));
        });
        var response = controller.create(request);
        for (String tenant : Set.of("first", "second")) {
            StepVerifier.create(response.contextWrite(trusted(tenant))).assertNext(r -> {
                assertThat(r.getStatusCode().value()).isEqualTo(201);
                assertThat(r.getBody().path("tenant").textValue()).isEqualTo(tenant);
            }).verifyComplete();
        }
    }

    @Test
    void oversizedChunkedBodyIsRejectedAndPooledBuffersAreReleased() {
        var buffers = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
        var first = buffers.allocateBuffer(20).write(new byte[20]);
        var last = buffers.allocateBuffer(13).write(new byte[13]);
        var req = MockServerHttpRequest.post("/v1/internal/tasks/T/sync").body(Flux.just(first, last));
        StepVerifier.create(controller.sync("T", req).contextWrite(trusted("t")))
                .expectErrorSatisfies(e -> assertThat(((WorkbenchTaskFault)e).status()).isEqualTo(413)).verify();
        assertThat(first.isAllocated()).isFalse();
        assertThat(last.isAllocated()).isFalse();
        verifyNoInteractions(creation, ingress);
    }

    @Test
    void webFluxMapsBoundedParsingErrorsWithoutCallingCreation() {
        var client = WebTestClient.bindToController(controller)
                .webFilter((exchange, chain) -> chain.filter(exchange).contextWrite(trusted("tenant"))).build();
        client.post().uri("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON).bodyValue("{} {}")
                .exchange().expectStatus().isBadRequest();
        client.post().uri("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON).bodyValue("x".repeat(33))
                .exchange().expectStatus().isEqualTo(413);
        verifyNoInteractions(creation, ingress);
    }
}
