/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskCreation;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskIngress;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.ServletInputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;

class WorkbenchHttpTest {
    private final WorkbenchTaskCreation creation = mock(WorkbenchTaskCreation.class);
    private final WorkbenchTaskIngress ingress = mock(WorkbenchTaskIngress.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var properties = new WorkbenchProperties();
        properties.setMaxBatchBytes(32);
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchInternalTaskController(
                new WorkbenchInternalTaskController.Input(mapper, properties), creation, ingress)).build();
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
    @ValueSource(booleans = {false, true})
    void dispatchesBothRoutesIndependentlyOfTenantHeaders(boolean sendHeaders) throws Exception {
        var payload = mapper.createObjectNode().put("key", "value");
        var response = mapper.createObjectNode().put("taskId", "T");
        when(creation.create(payload)).thenReturn(new WorkbenchTaskCreation.Result(true, response),
                new WorkbenchTaskCreation.Result(false, response));
        when(ingress.sync("T", payload)).thenReturn(response);
        var create = post("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON).content(payload.toString());
        var sync = post("/v1/internal/tasks/T/sync").contentType(MediaType.APPLICATION_JSON).content(payload.toString());
        if (sendHeaders) {
            create.header("X-Tenant-Id", "other", "ignored");
            sync.header("X-Tenant-Id", "other", "ignored");
        }
        mvc.perform(create).andExpect(status().isCreated()).andExpect(jsonPath("$.taskId").value("T"));
        mvc.perform(create).andExpect(status().isOk()).andExpect(jsonPath("$.taskId").value("T"));
        mvc.perform(sync).andExpect(status().isOk()).andExpect(jsonPath("$.taskId").value("T"));
    }

    @Test
    void enforcesBodyLimitsAndRejectsDuplicateKeysBeforeDispatch() throws Exception {
        mvc.perform(post("/v1/internal/tasks/T/sync").contentType(MediaType.APPLICATION_JSON)
                .content(" ".repeat(33))).andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON)
                .content("{\"x\":0,\"x\":1}")).andExpect(status().isBadRequest());
        verifyNoInteractions(creation, ingress);
    }
}
