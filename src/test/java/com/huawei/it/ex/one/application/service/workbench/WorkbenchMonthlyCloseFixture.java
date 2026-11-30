/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.facade.ChatSessionFacade;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.identity.VerifiedWorkbenchIdentity;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort.MachineGrant;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchConversationMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchOutputMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchQueryMapper;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.WorkbenchOutputDisplayAdapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.ibatis.session.Configuration;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import javax.sql.DataSource;

final class WorkbenchMonthlyCloseFixture implements AutoCloseable {
    static final UserContext LIN = new UserContext("demo", "u-lin", "Lin");
    static final UserContext ZHOU = new UserContext("demo", "u-zhou", "Zhou");
    static final String LEAD = "close-lead";
    static final String NEXT = "recon-agent";
    final AnnotationConfigApplicationContext app = new AnnotationConfigApplicationContext();
    final JdbcTemplate jdbc;
    final Map<String, ObjectNode> transactions = new HashMap<>();
    private final ThreadLocal<MachineGrant> grants = new ThreadLocal<>();

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions { }

    WorkbenchMonthlyCloseFixture(DataSource privateDatabase) throws Exception {
        jdbc = new JdbcTemplate(privateDatabase);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var example = mapper.readTree(Path.of("docs/architecture/workbench/monthly-close-example.json").toFile());
        example.required("transactions").forEach(tx -> transactions.put(tx.required("id").textValue(), (ObjectNode)tx));
        var tx = request("00");
        jdbc.update("insert into fin_ex_wb_task_schema_t values (?,?,?,?,?,now(),now())",
                tx.required("tenantId").asText(), tx.required("appId").asText(), tx.required("schemaVersion").asText(),
                tx.required("definition").toString(), tx.required("semanticDocRef").asText());
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(privateDatabase);
        var config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        factory.setConfiguration(config);
        List<Class<?>> mappers = List.of(WorkbenchMapper.class, WorkbenchConversationMapper.class,
                WorkbenchQueryMapper.class, WorkbenchOutputMapper.class);
        var xml = new Resource[mappers.size()];
        for (int i = 0; i < mappers.size(); i++) {
            String name = "mapper/persistence/" + mappers.get(i).getSimpleName() + ".opengauss.xml";
            String source = WorkbenchMonthlyClosePostgresFixture.resource(name);
            xml[i] = new ByteArrayResource(WorkbenchMonthlyClosePostgresFixture.postgresMapper(source)
                    .getBytes(StandardCharsets.UTF_8), name);
        }
        factory.setMapperLocations(xml);
        var sql = new SqlSessionTemplate(factory.getObject());
        mappers.forEach(type -> bean(type.getSimpleName(), sql.getMapper(type)));
        app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated",
                Map.of("financeex.workbench.enabled", true)));
        bean("transactionManager", new DataSourceTransactionManager(privateDatabase));
        bean("objectMapper", mapper);
        var props = new WorkbenchProperties();
        props.setEnabled(true);
        props.setSigningKey("monthly-close-fixture-only".repeat(2));
        bean("workbenchProperties", props);
        bean("domainAgentProperties", new DomainAgentProperties());
        bean("verifiedIdentity", (VerifiedWorkbenchIdentity) () -> ZHOU);
        bean("permissions", new WorkbenchAuthorizationPort() {
            @Override public Optional<MachineGrant> machine() { return Optional.ofNullable(grants.get()); }
        });
        registerChatBoundary();
        app.register(Transactions.class, WorkbenchIdentityTrust.class, WorkbenchAgentSkills.class,
                WorkbenchTaskAccess.class, WorkbenchTaskJson.class, WorkbenchTaskLedger.class, WorkbenchTaskSignals.class,
                WorkbenchTaskExtensions.class, WorkbenchPlanChanges.class, WorkbenchTaskCreation.class,
                WorkbenchTaskStateChanges.class, WorkbenchTaskIngress.class, DomainAgentResponseNormalizer.class,
                WorkbenchOutputDisplayAdapter.class, WorkbenchTaskOutputs.class, WorkbenchQueryCursor.class,
                WorkbenchTaskQueries.class, WorkbenchTaskLive.class, WorkbenchTaskSessions.class);
        app.refresh();
    }

    private void bean(String name, Object instance) { app.getBeanFactory().registerSingleton(name, instance); }

    // The only substituted use case is creation of an ordinary chat session outside Workbench.
    private void registerChatBoundary() {
        var chat = mock(ChatSessionFacade.class);
        var row = mock(ChatSession.class);
        String sessionId = "session_monthly_fixture";
        when(row.id()).thenReturn(sessionId);
        when(row.createdAt()).thenReturn(Instant.now());
        when(row.status()).thenReturn("ACTIVE");
        when(chat.createSession(any(), any(), isNull())).thenAnswer(call -> {
            UserContext user = call.getArgument(0);
            jdbc.update("insert into fin_ex_chat_session_t values (?,?,?,'ACTIVE')",
                    sessionId, user.tenantId(), user.ownerUserId());
            return row;
        });
        var repository = mock(SessionRepository.class);
        when(repository.lockAndFindForMessageMutation("demo", "u-zhou", sessionId)).thenReturn(row);
        bean("chatSessionFacade", chat);
        bean("sessionRepository", repository);
    }

    WorkbenchTaskAccess.Caller caller(String agent, Set<String> candidates) {
        grants.set(new MachineGrant("demo", "finance", Set.of(agent), Set.of("u-lin", "u-zhou"), candidates));
        try { return app.getBean(WorkbenchTaskAccess.class).authenticate(); }
        finally { grants.remove(); }
    }
    ObjectNode request(String id) { return (ObjectNode)transactions.get(id).required("request").deepCopy(); }
    ObjectNode expected(String id) { return (ObjectNode)transactions.get(id).required("response").deepCopy(); }

    @Override public void close() { app.close(); }
}
