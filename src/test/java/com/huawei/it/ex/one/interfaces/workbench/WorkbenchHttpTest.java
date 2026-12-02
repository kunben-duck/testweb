/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchAgentSkills;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskAccess;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskCreation;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskIngress;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.ServletInputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.util.List;

class WorkbenchHttpTest {
    private final WorkbenchTaskCreation creation = mock(WorkbenchTaskCreation.class);
    private final WorkbenchTaskIngress ingress = mock(WorkbenchTaskIngress.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var properties = new WorkbenchProperties();
        properties.setEnabled(true);
        properties.setMaxBatchBytes(32);
        var access = new WorkbenchTaskAccess(properties, new WorkbenchTaskJson(mapper), new WorkbenchAgentSkills(properties));
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchInternalTaskController(
                new WorkbenchInternalTaskController.Input(mapper, properties), creation, ingress, access)).build();
    }

    @Test
    void unknownContentLengthReadsAtMostLimitPlusOneByte() {
        var config = new WorkbenchProperties();
        config.setMaxBatchBytes(32);
        var input = new WorkbenchInternalTaskController.Input(new ObjectMapper(), config);
        var content = new ByteArrayInputStream(new byte[1024]);
        var request = new MockHttpServletRequest() {
            public long getContentLengthLong() { return -1; }
            public ServletInputStream getInputStream() { return new DelegatingServletInputStream(content); }
        };
        assertThatThrownBy(() -> input.read(request)).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                fault -> assertThat(fault.status()).isEqualTo(413));
        assertThat(content.available()).isEqualTo(1024 - 33);
    }

    @ParameterizedTest
    @MethodSource("com.huawei.it.ex.one.interfaces.workbench.WorkbenchTenantHeaderCases#invalidHeaders")
    void invalidTenantRejectedBeforeParsingOnBothRoutes(List<String> values) throws Exception {
        for (var path : List.of("/v1/internal/tasks", "/v1/internal/tasks/T/sync")) {
            var request = post(path).contentType(MediaType.APPLICATION_JSON).content("x".repeat(33))
                    .header("X-Task-Client", "product").header("Authorization", "Bearer ignored");
            values.forEach(value -> request.header(WorkbenchTenantHeaderCases.HEADER, value));
            mvc.perform(request).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_TENANT_HEADER"));
        }
        verifyNoInteractions(creation, ingress);
    }

    @Test
    void forwardsTenantFromHeaderOnBothRoutesWithoutCallerAdapter() throws Exception {
        when(creation.create(any(), any())).thenAnswer(i -> new WorkbenchTaskCreation.Result(true,
                mapper.createObjectNode().put("tenant", i.<WorkbenchTaskAccess.Caller>getArgument(0).tenant())));
        when(ingress.sync(any(), eq("T"), any())).thenAnswer(i ->
                mapper.createObjectNode().put("tenant", i.<WorkbenchTaskAccess.Caller>getArgument(0).tenant()));
        mvc.perform(post("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON)
                .header(WorkbenchTenantHeaderCases.HEADER, "A-1.z_9").content("{}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.tenant").value("A-1.z_9"));
        mvc.perform(post("/v1/internal/tasks/T/sync").contentType(MediaType.APPLICATION_JSON)
                .header(WorkbenchTenantHeaderCases.HEADER, "B").content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.tenant").value("B"));
    }

    @Test
    void validTenantDoesNotBypassBodyLimitsOrDuplicateKeyCheck() throws Exception {
        mvc.perform(post("/v1/internal/tasks/T/sync").contentType(MediaType.APPLICATION_JSON)
                .header(WorkbenchTenantHeaderCases.HEADER, "tenant")
                .content(" ".repeat(33))).andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON)
                .header(WorkbenchTenantHeaderCases.HEADER, "tenant")
                .content("{\"x\":0,\"x\":1}")).andExpect(status().isBadRequest());
        verifyNoInteractions(creation, ingress);
    }
}
