/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.agentdatapersistence;

import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillConfiguration;
import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillConfigurationException;
import com.huawei.it.ex.one.application.service.domainagentconfig.DomainAgentSkillConfigurationService;
import com.huawei.it.ex.one.common.error.SystemErrorCode;
import com.huawei.it.ex.one.common.error.SystemErrorLogEntry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.document.UploadedDocument;
import com.huawei.it.ex.one.domain.routing.RouteTarget;
import com.huawei.it.ex.one.domain.routing.RouteType;

import reactor.core.publisher.Mono;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** DomainAgent 调用前统一检查附件数量、技能附件类型及 assistant 留存策略。 */
@Component
public class AgentDataPersistenceGate {
    private static final AppLogger log = AppLoggerFactory.getLogger(AgentDataPersistenceGate.class);

    private final AgentDataPersistencePolicyService policyService;
    private final DomainAgentSkillConfigurationService configurationService;
    private final DomainAgentProperties domainAgentProperties;
    private final DomainAgentAttachmentCountValidator countValidator = new DomainAgentAttachmentCountValidator();
    private final DomainAgentAttachmentTypeValidator attachmentValidator =
            new DomainAgentAttachmentTypeValidator();

    public AgentDataPersistenceGate(
            AgentDataPersistencePolicyService policyService,
            DomainAgentSkillConfigurationService configurationService,
            DomainAgentProperties domainAgentProperties) {
        this.policyService = policyService;
        this.configurationService = configurationService;
        this.domainAgentProperties = domainAgentProperties == null
                ? new DomainAgentProperties()
                : domainAgentProperties;
    }

    /**
     * 仅 DomainAgent 使用可信 skillId 查询配置；Relay 和系统响应直接沿用当前留存状态。
     */
    public Mono<AgentDataPersistenceState> resolve(
            UserContext user,
            RouteTarget route,
            AgentDataPersistenceState state,
            RuntimeForwardHeaders forwardHeaders) {
        return evaluate(user, route, state, forwardHeaders, List.of())
                .map(Decision::state);
    }

    /** 保留不需要出站请求头的内部调用兼容入口。 */
    public Mono<AgentDataPersistenceState> resolve(
            UserContext user,
            RouteTarget route,
            AgentDataPersistenceState state) {
        return resolve(user, route, state, RuntimeForwardHeaders.empty());
    }

    /** 在同一次技能配置解析中完成留存策略、附件数量和类型校验。 */
    public Mono<Decision> evaluate(
            UserContext user,
            RouteTarget route,
            AgentDataPersistenceState state,
            RuntimeForwardHeaders forwardHeaders,
            List<UploadedDocument> documents) {
        AgentDataPersistenceState targetState = state == null
                ? new AgentDataPersistenceState(policyService.placeholderContent())
                : state;
        targetState.usePlaceholderContent(policyService.placeholderContent());
        if (route == null || route.type() != RouteType.DOMAIN_AGENT) {
            return Mono.just(Decision.allowed(targetState));
        }
        String skillId = route.selectedAgentCode();
        if (skillId == null || skillId.isBlank()) {
            return Mono.error(new DomainAgentSkillConfigurationException(
                    DomainAgentSkillConfigurationException.Reason.PROTOCOL_INVALID,
                    "Resolved DomainAgent route has no skillId"));
        }
        // 服务端硬上限先于配置读取；数量拒绝与类型拒绝共用终态提交，不提前物化 Binding。
        int serviceLimit = domainAgentProperties.normalizedMaxAttachments();
        if (countValidator.exceeds(documents, serviceLimit)) {
            return Mono.just(Decision.unsupported(targetState,
                    countValidator.payload(skillId, null, documents.size(), serviceLimit, "SERVICE")));
        }
        boolean attachmentCheckRequired = attachmentValidator.requiresConfiguration(documents);
        if (!policyService.enabled() && !attachmentCheckRequired) {
            return Mono.just(Decision.allowed(targetState));
        }
        // 留存与两项附件检查共享本次不可变配置快照，不分别读取缓存或调用 Provider。
        return configurationService.resolve(user, skillId, forwardHeaders)
                .map(configuration -> evaluateConfiguration(targetState, skillId, documents, configuration))
                .doOnNext(decision -> {
                    if (forwardHeaders != null && forwardHeaders.calendarInvocation() != null
                            && decision.state().placeholderMode()) {
                        throw new IllegalStateException("Calendar chat requires retained answer history");
                    }
                })
                .onErrorResume(DomainAgentSkillConfigurationException.class, error -> {
                    // 留存策略不能在配置未知时放宽；仅做附件检查时沿用失败开放，不等同于空配置放行。
                    if (policyService.enabled()) {
                        return Mono.error(error);
                    }
                    log.warn(SystemErrorLogEntry.builder(SystemErrorCode.CONFIGURATION_INVALID,
                                    "DomainAgent skill configuration unavailable; attachment validation is skipped")
                            .operation("domain-agent-attachment.config")
                            .attribute("skillId", skillId)
                            .build(), error);
                    return Mono.just(Decision.allowed(targetState));
                });
    }

    private Decision evaluateConfiguration(AgentDataPersistenceState state, String skillId,
                                           List<UploadedDocument> documents,
                                           DomainAgentSkillConfiguration configuration) {
        if (policyService.enabled()) {
            state.tighten(policyService.resolve(skillId, configuration));
        }
        if (countValidator.exceeds(documents, configuration.allowedUploadCount())) {
            return Decision.unsupported(state, countValidator.payload(
                    skillId, configuration.skillName(), documents.size(),
                    configuration.allowedUploadCount(), "SKILL"));
        }
        DomainAgentAttachmentTypeValidator.Validation validation =
                attachmentValidator.validate(configuration, documents);
        if (validation.malformed()) {
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.CONFIGURATION_INVALID,
                            "DomainAgent attachment type configuration is invalid; validation is skipped")
                    .operation("domain-agent-attachment.validate")
                    .attribute("skillId", skillId)
                    .build());
        }
        return validation.unsupported()
                ? Decision.unsupported(
                        state,
                        attachmentValidator.payload(skillId, configuration.skillName(), validation))
                : Decision.allowed(state);
    }

    public record Decision(Status status, AgentDataPersistenceState state, Map<String, Object> payload) {
        public Decision {
            payload = payload == null ? Map.of() : Map.copyOf(payload);
        }

        public static Decision allowed(AgentDataPersistenceState state) {
            return new Decision(Status.ALLOW, state, Map.of());
        }

        public static Decision unsupported(
                AgentDataPersistenceState state,
                Map<String, Object> payload) {
            return new Decision(Status.UNSUPPORTED_ATTACHMENT, state, payload);
        }

        public boolean unsupportedAttachment() {
            return status == Status.UNSUPPORTED_ATTACHMENT;
        }
    }

    public enum Status {
        ALLOW,
        UNSUPPORTED_ATTACHMENT
    }
}
