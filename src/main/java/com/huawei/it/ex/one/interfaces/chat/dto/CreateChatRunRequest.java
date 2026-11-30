/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 前端聊天请求 DTO。
 *
 * <p>该 DTO 是正式版唯一提问入口 {@code POST /v1/chat/runs} 的请求体。
 * 请求不再携带 IM 消息类型或响应模式；当前只有对话消息，文档通过 attachments
 * 作为上下文资源引用传入。身份信息统一由服务端请求入口解析，不允许前端透传。</p>
 *
 * @param commandId 前端命令标识，用于幂等和排障。
 * @param sessionId 前端聊天会话标识。
 * @param conversationId 前端对话标识，通常与 sessionId 一致或为空。
 * @param message 用户输入文本；NEXT 模式携带有效附件时可为空，历史正文保持为空，仅 IntentAgent query 会追加可信文件名。
 * @param runMode 消息树写入模式，默认 NEXT；可选 EDIT_USER、REGENERATE_ASSISTANT、CONTINUE_INTERACTION。
 * @param parentMessageId NEXT 模式显式父节点；为空时使用会话 current leaf。
 * @param editedMessageId EDIT_USER 模式被编辑的 user 消息。
 * @param regeneratedMessageId REGENERATE_ASSISTANT 模式被重新生成的 assistant 消息。
 * @param forceReroute 前端要求本轮强制重新路由；非必填，默认 false。
 * @param interactionId CONTINUE_INTERACTION 模式续接的 Interaction 请求 ID。
 * @param approved 审批、确认或切换确认结果；澄清类可省略。
 * @param scope 授权或确认范围；澄清类默认 once。
 * @param questionnaireAnswers 澄清问题答案。
 * @param attachments 本轮关联附件列表。
 * @param targetType 显式目标类型；支持 DOMAIN_AGENT、DOMAIN_EXPERT、INTENT_EXPERT，为空时走普通路由。
 * @param targetId 显式目标 ID；DOMAIN_AGENT 为技能 ID，DOMAIN_EXPERT 为 Relay roleName，INTENT_EXPERT 为父专家 ID。
 * @param selectedIntent 前端显式选择目标时提供的展示用意图摘要；不参与路由判断。
 * @param metadata 前端扩展元数据；DomainAgent 直连时会作为下游请求 body 透传。
 * @param appId 自动创建会话时保存的应用标识；已有会话中若传入必须与原值一致。
 * @param appName 自动创建会话时保存的应用名称快照；存在时必须同时提供 appId。
 * @param agentMode 可选 Agent 模式完整快照；空 selections 表示显式清除。
 * @param interactionAction Interaction 专用动作；当前仅 AMBIGUOUS_ROUTE 支持 AUTO_SELECT。
 * @param language 会话标题总结语言；为空时使用服务端默认语言，不进入下游请求。
 * @param channel 请求来源渠道；自动创建会话时保存，为空时默认 web；跨端续聊不校验或改写原会话渠道。
 * @param intentAccessName 可选Intent入口名称；空值使用服务端默认配置。
 * @param selectedExpert 聚合意图专家展示摘要；仅与targetType=INTENT_EXPERT同时使用。
 */
public record CreateChatRunRequest(
        @Size(max = 128, message = "commandId 长度不能超过 128")
        String commandId,
        @Size(max = 64, message = "sessionId 长度不能超过 64")
        String sessionId,
        @Size(max = 64, message = "conversationId 长度不能超过 64")
        String conversationId,
        @Size(max = 20000, message = "message 长度不能超过 20000")
        String message,
        @Size(max = 32, message = "runMode 长度不能超过 32")
        String runMode,
        @Size(max = 64, message = "parentMessageId 长度不能超过 64")
        String parentMessageId,
        @Size(max = 64, message = "editedMessageId 长度不能超过 64")
        String editedMessageId,
        @Size(max = 64, message = "regeneratedMessageId 长度不能超过 64")
        String regeneratedMessageId,
        Boolean forceReroute,
        @Size(max = 64, message = "interactionId 长度不能超过 64")
        String interactionId,
        Boolean approved,
        @Size(max = 32, message = "scope 长度不能超过 32")
        String scope,
        @Size(max = 50, message = "questionnaireAnswers 最多允许 50 个字段")
        Map<String, Object> questionnaireAnswers,
        @Valid
        @Size(max = 20, message = "单次聊天最多引用 20 个附件")
        List<ChatAttachmentDto> attachments,
        @Size(max = 32, message = "targetType 长度不能超过 32")
        String targetType,
        @Size(max = 128, message = "targetId 长度不能超过 128")
        String targetId,
        @Valid
        ChatSelectedIntentDto selectedIntent,
        @Size(max = 50, message = "metadata 最多允许 50 个字段")
        Map<String, Object> metadata,
        @Size(max = 128, message = "appId 长度不能超过 128")
        String appId,
        @Size(max = 256, message = "appName 长度不能超过 256")
        String appName,
        @Valid
        ChatAgentModeDto agentMode,
        @Size(max = 32, message = "interactionAction 长度不能超过 32")
        String interactionAction,
        @Size(max = 32, message = "language 长度不能超过 32")
        String language,
        @Size(max = 64, message = "channel 长度不能超过 64")
        String channel,
        @Size(max = 128, message = "intentAccessName 长度不能超过 128")
        String intentAccessName,
        @Valid
        ChatSelectedExpertDto selectedExpert,
        com.fasterxml.jackson.databind.JsonNode workbenchAction
) {
    public CreateChatRunRequest(
            String commandId, String sessionId, String conversationId, String message, String runMode,
            String parentMessageId, String editedMessageId, String regeneratedMessageId, Boolean forceReroute,
            String interactionId, Boolean approved, String scope, Map<String, Object> questionnaireAnswers,
            List<ChatAttachmentDto> attachments, String targetType, String targetId,
            ChatSelectedIntentDto selectedIntent, Map<String, Object> metadata, String appId, String appName,
            ChatAgentModeDto agentMode, String interactionAction, String language, String channel,
            String intentAccessName, ChatSelectedExpertDto selectedExpert) {
        this(commandId, sessionId, conversationId, message, runMode, parentMessageId, editedMessageId,
                regeneratedMessageId, forceReroute, interactionId, approved, scope, questionnaireAnswers,
                attachments, targetType, targetId, selectedIntent, metadata, appId, appName, agentMode,
                interactionAction, language, channel, intentAccessName, selectedExpert, null);
    }
    /** 兼容尚未携带聚合意图专家摘要的完整请求构造器。 */
    public CreateChatRunRequest(
            String commandId, String sessionId, String conversationId, String message, String runMode,
            String parentMessageId, String editedMessageId, String regeneratedMessageId, Boolean forceReroute,
            String interactionId, Boolean approved, String scope, Map<String, Object> questionnaireAnswers,
            List<ChatAttachmentDto> attachments, String targetType, String targetId,
            ChatSelectedIntentDto selectedIntent, Map<String, Object> metadata, String appId, String appName,
            ChatAgentModeDto agentMode, String interactionAction, String language, String channel,
            String intentAccessName) {
        this(commandId, sessionId, conversationId, message, runMode, parentMessageId, editedMessageId,
                regeneratedMessageId, forceReroute, interactionId, approved, scope, questionnaireAnswers,
                attachments, targetType, targetId, selectedIntent, metadata, appId, appName, agentMode,
                interactionAction, language, channel, intentAccessName, null);
    }

    /** 兼容尚未携带Intent入口名称的完整请求构造器。 */
    public CreateChatRunRequest(
            String commandId, String sessionId, String conversationId, String message, String runMode,
            String parentMessageId, String editedMessageId, String regeneratedMessageId, Boolean forceReroute,
            String interactionId, Boolean approved, String scope, Map<String, Object> questionnaireAnswers,
            List<ChatAttachmentDto> attachments, String targetType, String targetId,
            ChatSelectedIntentDto selectedIntent, Map<String, Object> metadata, String appId, String appName,
            ChatAgentModeDto agentMode, String interactionAction, String language, String channel) {
        this(commandId, sessionId, conversationId, message, runMode, parentMessageId, editedMessageId,
                regeneratedMessageId, forceReroute, interactionId, approved, scope, questionnaireAnswers,
                attachments, targetType, targetId, selectedIntent, metadata, appId, appName, agentMode,
                interactionAction, language, channel, null);
    }

    /** 兼容尚未携带会话渠道的完整请求构造器。 */
    public CreateChatRunRequest(
            String commandId, String sessionId, String conversationId, String message, String runMode,
            String parentMessageId, String editedMessageId, String regeneratedMessageId, Boolean forceReroute,
            String interactionId, Boolean approved, String scope, Map<String, Object> questionnaireAnswers,
            List<ChatAttachmentDto> attachments, String targetType, String targetId,
            ChatSelectedIntentDto selectedIntent, Map<String, Object> metadata, String appId, String appName,
            ChatAgentModeDto agentMode, String interactionAction, String language) {
        this(commandId, sessionId, conversationId, message, runMode, parentMessageId, editedMessageId,
                regeneratedMessageId, forceReroute, interactionId, approved, scope, questionnaireAnswers,
                attachments, targetType, targetId, selectedIntent, metadata, appId, appName, agentMode,
                interactionAction, language, null, null);
    }

    /** 兼容尚未携带标题总结语言的完整请求构造器。 */
    public CreateChatRunRequest(
            String commandId, String sessionId, String conversationId, String message, String runMode,
            String parentMessageId, String editedMessageId, String regeneratedMessageId, Boolean forceReroute,
            String interactionId, Boolean approved, String scope, Map<String, Object> questionnaireAnswers,
            List<ChatAttachmentDto> attachments, String targetType, String targetId,
            ChatSelectedIntentDto selectedIntent, Map<String, Object> metadata, String appId, String appName,
            ChatAgentModeDto agentMode, String interactionAction) {
        this(commandId, sessionId, conversationId, message, runMode, parentMessageId, editedMessageId,
                regeneratedMessageId, forceReroute, interactionId, approved, scope, questionnaireAnswers,
                attachments, targetType, targetId, selectedIntent, metadata, appId, appName, agentMode,
                interactionAction, null, null, null);
    }

    /** 兼容尚未携带 Interaction 动作的完整请求构造器。 */
    public CreateChatRunRequest(
            String commandId, String sessionId, String conversationId, String message, String runMode,
            String parentMessageId, String editedMessageId, String regeneratedMessageId, Boolean forceReroute,
            String interactionId, Boolean approved, String scope, Map<String, Object> questionnaireAnswers,
            List<ChatAttachmentDto> attachments, String targetType, String targetId,
            ChatSelectedIntentDto selectedIntent, Map<String, Object> metadata, String appId, String appName,
            ChatAgentModeDto agentMode) {
        this(commandId, sessionId, conversationId, message, runMode, parentMessageId, editedMessageId,
                regeneratedMessageId, forceReroute, interactionId, approved, scope, questionnaireAnswers,
                attachments, targetType, targetId, selectedIntent, metadata, appId, appName, agentMode,
                null, null, null, null);
    }

    /** 兼容尚未携带 Agent 模式的完整请求构造器。 */
    public CreateChatRunRequest(
            String commandId, String sessionId, String conversationId, String message, String runMode,
            String parentMessageId, String editedMessageId, String regeneratedMessageId, Boolean forceReroute,
            String interactionId, Boolean approved, String scope, Map<String, Object> questionnaireAnswers,
            List<ChatAttachmentDto> attachments, String targetType, String targetId,
            ChatSelectedIntentDto selectedIntent, Map<String, Object> metadata, String appId, String appName) {
        this(commandId, sessionId, conversationId, message, runMode, parentMessageId, editedMessageId,
                regeneratedMessageId, forceReroute, interactionId, approved, scope, questionnaireAnswers,
                attachments, targetType, targetId, selectedIntent, metadata, appId, appName,
                null, null, null, null, null);
    }

    /** 兼容尚未携带 App Tag 的完整请求构造器。 */
    public CreateChatRunRequest(
            String commandId, String sessionId, String conversationId, String message, String runMode,
            String parentMessageId, String editedMessageId, String regeneratedMessageId, Boolean forceReroute,
            String interactionId, Boolean approved, String scope, Map<String, Object> questionnaireAnswers,
            List<ChatAttachmentDto> attachments, String targetType, String targetId,
            ChatSelectedIntentDto selectedIntent, Map<String, Object> metadata) {
        this(commandId, sessionId, conversationId, message, runMode, parentMessageId, editedMessageId,
                regeneratedMessageId, forceReroute, interactionId, approved, scope, questionnaireAnswers,
                attachments, targetType, targetId, selectedIntent, metadata,
                null, null, null, null, null, null);
    }

    /**
     * 创建普通继续提问请求。
     *
     * <p>普通 NEXT 提问不需要携带消息树编辑字段，因此保留该构造器让调用方只传核心会话、
     * 文本、附件和元数据。</p>
     */
    public CreateChatRunRequest(String commandId, String sessionId, String conversationId, String message,
                                List<ChatAttachmentDto> attachments, Map<String, ?> metadata) {
        this(commandId, sessionId, conversationId, message, null, null, null, null, null, null, null, null, null,
                attachments, null, null, null, copyMetadata(metadata), null, null, null, null, null, null, null);
    }

    private static Map<String, Object> copyMetadata(Map<String, ?> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        metadata.forEach(copy::put);
        return copy;
    }
}
