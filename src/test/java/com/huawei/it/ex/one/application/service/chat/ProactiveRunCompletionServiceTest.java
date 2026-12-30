/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.integration.agent.MessageSkillContext;
import com.huawei.it.ex.one.application.integration.agent.ProactiveDispatch;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.memory.ChatMessageRepository;
import com.huawei.it.ex.one.application.integration.notification.AppMessageCommand;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.integration.proactive.ProactiveTaskReport;
import com.huawei.it.ex.one.application.service.observation.ObservationTestFixture;
import com.huawei.it.ex.one.domain.chat.ChatInteractionRequest;
import com.huawei.it.ex.one.domain.chat.ChatInteractionType;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunMode;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.StoredChatEvent;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

class ProactiveRunCompletionServiceTest {
    private final TransactionTemplate transaction = new TransactionTemplate(new ObservationTestFixture.LocalTransactions());
    private final SessionRepository sessions = mock(SessionRepository.class);
    private final LinkedBlockingQueue<AppMessageCommand> reminders = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<ProactiveTaskReport> reports = new LinkedBlockingQueue<>();
    private final Instant now = Instant.now();
    private final ChatSession session = new ChatSession("s", "t", "101", "费用", "ACTIVE", "web",
            "finance", "财务", "a", "s", null, null, 2L, 0, 0, null, now, now, true);
    private final ChatMessage query = new ChatMessage("q", "t", "101", "s", "user", "查询", null, now);
    private final ChatMessage answer = new ChatMessage("a", "t", "101", "s", "assistant", "金额", null, now);

    @ParameterizedTest
    @CsvSource({"COMPLETED,TASK_COMPLETED", "WAITING_USER,ACTION_REQUIRED", "FAILED,TASK_FAILED", "CANCELLED,"})
    void terminalSnapshotsAndRemindersAreIndependentAndOnlySentAfterCommit(ChatRunStatus status, String type)
            throws Exception {
        var run = run(status);
        var waiting = status == ChatRunStatus.WAITING_USER ? interaction(ChatInteractionType.INTENT_CLARIFICATION) : null;
        when(sessions.reveal("t", "101", "s", 9)).thenReturn(true);
        try (var service = service()) {
            transaction.executeWithoutResult(tx -> {
                service.complete(run, event(status), session,
                        new ProactiveRunCompletionService.Result(query, answer, waiting, false,
                                new ProactiveDispatch.Target("expense", true)));
                assertThat(reports).isEmpty();
                assertThat(reminders).isEmpty();
            });
            var report = reports.poll(3, TimeUnit.SECONDS);
            assertThat(report).isNotNull();
            assertThat(report.globalUserId()).isEqualTo("101");
            assertThat(report.employeeNumber()).isEqualTo("0001");
            assertThat(report.queryContent()).isEqualTo("查询");
            assertThat(report.nodeOrder()).isOne();
            assertThat(report.lastAgentName()).isEqualTo("初始技能");
            assertThat(report.lastMessageId()).isEqualTo("a");
            assertThat(report.selectedSkillIsReject()).isEqualTo("N");
            assertThat(report.contentText()).isEqualTo(waiting == null ? "金额" : null);
            assertThat(report.isPassClear()).isEqualTo(waiting == null ? "N" : "Y");
            assertThat(report.errorCode()).isEqualTo(switch (status) {
                case FAILED -> "SERVICE_FAILURE";
                case CANCELLED -> "CANCELLED";
                default -> null;
            });
            assertThat(new ObjectMapper().valueToTree(report).size()).isEqualTo(25);
            if (type == null) {
                assertThat(reminders.poll(100, TimeUnit.MILLISECONDS)).isNull();
            } else {
                var command = reminders.poll(3, TimeUnit.SECONDS);
                assertThat(command.messageType()).isEqualTo(type);
                assertThat(command.businessId()).isEqualTo("r");
                assertThat(command.target().interactionId()).isEqualTo(waiting == null ? null : "i");
                assertThat(command.target().appId()).isEqualTo("finance");
            }
        }
    }

    @Test
    void unknownTargetNameDoesNotInheritOriginalNameAndPlaceholderIsNeverReported() throws Exception {
        ChatRun rerouted = ProactiveRunContext.withRefusal(run(ChatRunStatus.COMPLETED))
                .withMetadata(Map.of(MessageSkillContext.RUN_METADATA_KEY, "other"));
        ChatMessage placeholder = answer.withMetadataJson("""
                {"agentDataPersistence":{"policy":"ASSISTANT_PLACEHOLDER"}}""");
        when(sessions.reveal("t", "101", "s", 9)).thenReturn(true);
        try (var service = service()) {
            transaction.executeWithoutResult(tx -> service.complete(rerouted, event(rerouted.status()), session,
                    new ProactiveRunCompletionService.Result(query, placeholder, null, false,
                            new ProactiveDispatch.Target("other", true))));
            var report = reports.poll(3, TimeUnit.SECONDS);
            assertThat(report.lastAgentId()).isEqualTo("other");
            assertThat(report.lastAgentName()).isNull();
            assertThat(report.selectedSkillName()).isEqualTo("初始技能");
            assertThat(report.selectedSkillIsReject()).isEqualTo("Y");
            assertThat(report.contentText()).isNull();
        }
    }

    @Test
    void copiedOrLegacyMetadataCannotTurnAnotherRunIntoAProactiveRun() {
        var run = run(ChatRunStatus.RUNNING);
        assertThat(ProactiveRunContext.active(run)).isTrue();
        var origin = new ProactiveRunContext("expense", null, null, null, null, null);
        assertThat(ProactiveRunContext.active(run.withMetadata(Map.of(
                ProactiveRunContext.KEY, origin.snapshot("previous"))))).isFalse();
        assertThat(ProactiveRunContext.active(run.withMetadata(Map.of(
                ProactiveRunContext.KEY, Map.of("selectedSkillId", "expense"))))).isFalse();
    }

    @Test
    void blockedThenFailingReminderDoesNotDelayReportOrRollbackCompletion() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        when(sessions.reveal("t", "101", "s", 9)).thenReturn(true);
        try (var service = new ProactiveRunCompletionService(sessions, mock(ChatMessageRepository.class),
                mock(UserNotificationPublisher.class), Optional.of(command -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                    throw new IllegalStateException("adapter unavailable");
                }), Optional.of(reports::add))) {
            try {
                transaction.executeWithoutResult(tx -> service.complete(
                        run(ChatRunStatus.COMPLETED), event(ChatRunStatus.COMPLETED), session,
                        new ProactiveRunCompletionService.Result(query, answer, null, false, null)));
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(reports.poll(2, TimeUnit.SECONDS)).isNotNull();
                assertThat(done.getCount()).isOne();
            } finally {
                release.countDown();
            }
            assertThat(done.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void rollbackOrLostVisibilityCasDoesNotDispatch() throws Exception {
        when(sessions.reveal("t", "101", "s", 9)).thenReturn(true, false);
        try (var service = service()) {
            Runnable action = () -> service.complete(run(ChatRunStatus.COMPLETED), event(ChatRunStatus.COMPLETED),
                    session, new ProactiveRunCompletionService.Result(query, answer, null, false, null));
            transaction.executeWithoutResult(tx -> {
                action.run();
                tx.setRollbackOnly();
            });
            assertThatThrownBy(() -> transaction.executeWithoutResult(tx -> action.run()))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(reminders.poll(100, TimeUnit.MILLISECONDS)).isNull();
            assertThat(reports).isEmpty();
        }
    }

    private ProactiveRunCompletionService service() {
        return new ProactiveRunCompletionService(sessions, mock(ChatMessageRepository.class),
                mock(UserNotificationPublisher.class), Optional.of(reminders::add), Optional.of(reports::add));
    }

    private ChatRun run(ChatRunStatus status) {
        var origin = new ProactiveRunContext("expense", "初始技能", null, "0001", null, null);
        return new ChatRun("r", "t", "101", "s", status, "DOMAIN_AGENT", "expense", "domain-agent",
                "downstream", ChatRunMode.NEXT, null, "q", "a", 2L, 9L, null, now, now,
                Map.of(ProactiveRunContext.KEY, origin.snapshot("r"), MessageSkillContext.RUN_METADATA_KEY, "expense"),
                now, now);
    }

    private StoredChatEvent event(ChatRunStatus status) {
        return new StoredChatEvent("r", "s", 9, "run." + status.name().toLowerCase(java.util.Locale.ROOT),
                now, Map.of("code", "SERVICE_FAILURE", "message", "private"));
    }

    private ChatInteractionRequest interaction(ChatInteractionType type) {
        var waiting = mock(ChatInteractionRequest.class);
        when(waiting.id()).thenReturn("i");
        when(waiting.interactionType()).thenReturn(type);
        return waiting;
    }
}
