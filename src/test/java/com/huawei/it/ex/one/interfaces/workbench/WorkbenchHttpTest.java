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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

import jakarta.servlet.ServletInputStream;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.util.Optional;
import java.util.Set;

class WorkbenchHttpTest {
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

    @Test
    void authenticateBeforeParsingAndRejectOversizeOrDuplicateJsonKeys() throws Exception {
        var mapper = new ObjectMapper();
        var properties = new WorkbenchProperties();
        properties.setEnabled(true);
        properties.setMaxBatchBytes(32);
        var port = mock(WorkbenchAuthorizationPort.class);
        var creation = mock(WorkbenchTaskCreation.class);
        var ingress = mock(WorkbenchTaskIngress.class);
        var controller = new WorkbenchInternalTaskController(new WorkbenchInternalTaskController.Input(mapper, properties),
                creation, ingress, new WorkbenchTaskAccess(properties, new WorkbenchTaskJson(mapper),
                new WorkbenchAgentSkills(properties), Optional.of(port), new WorkbenchIdentityTrust(null)));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var unauthorized = mvc.perform(post("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON)
                .header("X-Task-Client", "product").header("Authorization", "Bearer test-only")
                .content("invalid json".repeat(60))).andExpect(status().isUnauthorized()).andReturn();
        assertThat(unauthorized.getResponse().getContentAsString()).contains("SERVICE_IDENTITY_REQUIRED");
        when(port.machine()).thenReturn(Optional.of(new MachineGrant("tenant", "app", Set.of("A"), Set.of(), Set.of())));
        mvc.perform(post("/v1/internal/tasks/T/sync").contentType(MediaType.APPLICATION_JSON)
                .content(" ".repeat(33))).andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/v1/internal/tasks").contentType(MediaType.APPLICATION_JSON)
                .content("{\"x\":0,\"x\":1}")).andExpect(status().isBadRequest());
        verifyNoInteractions(creation, ingress);
    }
}
