/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.application.integration.agent.SelectedIntentContext;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.AttachmentRef;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatInteractionRequest;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunMessagePlan;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.MessageChannel;

import java.util.List;
import java.util.Map;

/** Selects the transactional admission service or its existing compatibility path. */
final class ChatRunAdmissionCoordinator {
    private final SessionApplicationService sessionService;
    private final ChatRunApplicationService chatRunService;
    private final ChatInteractionApplicationService interactionService;
    private volatile ChatRunAdmissionCommitService commitService;

    ChatRunAdmissionCoordinator(SessionApplicationService sessionService,
                                ChatRunApplicationService chatRunService,
                                ChatInteractionApplicationService interactionService) {
        this.sessionService = sessionService;
        this.chatRunService = chatRunService;
        this.interactionService = interactionService;
    }

    void setCommitService(ChatRunAdmissionCommitService commitService) {
        this.commitService = commitService;
    }

    boolean transactionalAdmissionAvailable() {
        return commitService != null;
    }

    ChatRunAdmissionCommitService.AdmissionResult admitProactive(
            StandardRunInputPreparer.PreparedRun prepared, ProactiveRunContext origin) {
        return commitService.commitProactive(prepared.user(), prepared.command(), prepared.session(),
                prepared.runId(), origin);
    }

    ChatRunAdmissionCommitService.AdmissionResult admitStandard(
            StandardAdmission request) {
        ChatRunAdmissionCommitService service = commitService;
        if (service == null) {
            if (request.explicitRuntimeTarget() != null
                    && request.explicitRuntimeTarget().intentExpert()) {
                throw new IllegalStateException("聚合意图专家需要事务化Run admission");
            }
            return legacyStandardAdmission(request);
        }
        if (request.explicitRuntimeTarget() != null
                && request.explicitRuntimeTarget().intentExpert()) {
            return service.commitIntentExpert(new ChatRunAdmissionCommitService.DirectRuntimeAdmissionCommand(
                    request.user(),
                    request.command(),
                    request.session(),
                    request.runId(),
                    request.attachments(),
                    request.explicitRuntimeTarget()));
        }
        if (request.explicitRuntimeTarget() != null) {
            return service.commitDirectRuntime(new ChatRunAdmissionCommitService.DirectRuntimeAdmissionCommand(
                    request.user(),
                    request.command(),
                    request.session(),
                    request.runId(),
                    request.attachments(),
                    request.explicitRuntimeTarget()));
        }
        return service.commit(
                request.user(),
                request.command(),
                request.session(),
                request.runId(),
                request.attachments());
    }

    ChatRunAdmissionCommitService.AdmissionResult admitIntentClarification(
            IntentClarificationAdmission request) {
        ChatRunAdmissionCommitService service = commitService;
        if (service == null) {
            return legacyIntentClarificationAdmission(request);
        }
        if (!InteractionMessageStrategy.newTurn(request.interaction())) {
            return service.commitReusableIntentClarification(
                    new ChatRunAdmissionCommitService.IntentClarificationAdmissionCommand(
                            request.user(),
                            request.session(),
                            request.runId(),
                            request.interaction(),
                            request.messageText(),
                            request.attachments(),
                            request.runMetadata(),
                            request.messageMetadata(), request.channel()));
        }
        return service.commitIntentClarification(
                new ChatRunAdmissionCommitService.IntentClarificationAdmissionCommand(
                        request.user(),
                        request.session(),
                        request.runId(),
                        request.interaction(),
                        request.messageText(),
                        request.attachments(),
                        request.runMetadata(),
                        request.messageMetadata(), request.channel()));
    }

    ChatRunAdmissionCommitService.AdmissionResult admitCandidateSwitch(
            CandidateSwitchAdmission request) {
        ChatRunAdmissionCommitService service = commitService;
        if (service == null) {
            throw new IllegalStateException("候选技能切换需要事务化Run admission");
        }
        return service.commitCandidateSwitch(
                new ChatRunAdmissionCommitService.CandidateSwitchAdmissionCommand(
                        request.user(),
                        request.command(),
                        request.runId(),
                        request.source()));
    }

    private ChatRunAdmissionCommitService.AdmissionResult legacyStandardAdmission(
            StandardAdmission request) {
        ChatRunMessagePlan messagePlan = sessionService.prepareRunMessage(
                request.user(),
                request.command(),
                request.session(),
                request.runId(),
                request.attachments());
        ChatRun run = chatRunService.createRunning(new CreateChatRunContext(
                request.runId(),
                request.user(),
                request.session().id(),
                null,
                null,
                SelectedIntentContext.removeReserved(request.command().metadata()),
                messagePlan.runMode(),
                messagePlan.parentMessageId(),
                messagePlan.userMessage().id(),
                MessageChannel.fromRequest(request.command().channel())));
        return new ChatRunAdmissionCommitService.AdmissionResult(messagePlan, run);
    }

    private ChatRunAdmissionCommitService.AdmissionResult legacyIntentClarificationAdmission(
            IntentClarificationAdmission request) {
        if (!InteractionMessageStrategy.newTurn(request.interaction())) {
            sessionService.lockForMessageMutation(
                    request.user().tenantId(),
                    request.user().ownerUserId(),
                    request.session());
            ChatRunMessagePlan messagePlan = sessionService.prepareReusableIntentClarification(
                    request.user(),
                    request.session(),
                    request.runId(),
                    request.interaction(),
                    request.attachments());
            ChatRun run = chatRunService.createInteractionRunning(new CreateChatRunContext(
                    request.runId(),
                    request.user(),
                    request.session().id(),
                    null,
                    null,
                    request.runMetadata(),
                    com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                    messagePlan.parentMessageId(),
                    messagePlan.userMessage().id(), request.channel()), request.interaction().id());
            return new ChatRunAdmissionCommitService.AdmissionResult(messagePlan, run);
        }
        ChatRunMessagePlan messagePlan = sessionService.prepareIntentClarificationAnswer(
                request.user(),
                request.session(),
                request.runId(),
                request.interaction().assistantMessageId(),
                request.messageText(),
                request.attachments(),
                request.messageMetadata(), request.channel());
        ChatRun run = chatRunService.createInteractionRunning(new CreateChatRunContext(
                request.runId(),
                request.user(),
                request.session().id(),
                null,
                null,
                request.runMetadata(),
                com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                messagePlan.parentMessageId(),
                messagePlan.userMessage().id(), request.channel()), request.interaction().id());
        if (interactionService.markAnsweredForRun(request.interaction(), request.runId()) != 1) {
            throw new IllegalStateException(
                    "意图澄清 Interaction 已不再由当前 continuation run 持有");
        }
        return new ChatRunAdmissionCommitService.AdmissionResult(messagePlan, run);
    }

    record StandardAdmission(
            UserContext user,
            ChatCommand command,
            ChatSession session,
            String runId,
            List<AttachmentRef> attachments,
            ExplicitRuntimeTarget explicitRuntimeTarget,
            boolean directRuntimeWaitBypass
    ) {
    }

    record CandidateSwitchAdmission(
            UserContext user,
            ChatCommand command,
            String runId,
            CandidateSwitchRunSource source
    ) {
    }

    record IntentClarificationAdmission(
            UserContext user,
            ChatSession session,
            String runId,
            ChatInteractionRequest interaction,
            String messageText,
            List<AttachmentRef> attachments,
            Map<String, Object> runMetadata,
            Map<String, Object> messageMetadata,
            String channel
    ) {
        IntentClarificationAdmission(UserContext user, ChatSession session, String runId,
                                      ChatInteractionRequest interaction, String messageText,
                                      List<AttachmentRef> attachments, Map<String, Object> runMetadata,
                                      Map<String, Object> messageMetadata) {
            this(user, session, runId, interaction, messageText, attachments, runMetadata, messageMetadata, null);
        }

        IntentClarificationAdmission(
                UserContext user,
                ChatSession session,
                String runId,
                ChatInteractionRequest interaction,
                String messageText,
                List<AttachmentRef> attachments,
                Map<String, Object> runMetadata) {
            this(user, session, runId, interaction, messageText, attachments, runMetadata, Map.of());
        }
    }
}
