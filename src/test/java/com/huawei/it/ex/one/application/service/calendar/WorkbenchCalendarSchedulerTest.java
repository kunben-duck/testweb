/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Candidate;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Due;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Stop;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Result;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class WorkbenchCalendarSchedulerTest {
    final WorkbenchProperties workbench = new WorkbenchProperties();
    final WorkbenchCalendarProperties config = new WorkbenchCalendarProperties();
    final ScheduledActivityStore store = mock(ScheduledActivityStore.class);
    final WorkbenchCalendarChatPort chat = mock(WorkbenchCalendarChatPort.class);
    final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    final WorkbenchCalendarScheduler scheduler = new WorkbenchCalendarScheduler(workbench, config, store, chat, transactions);
    final Candidate key = new Candidate("a", "t", "app", 1);
    final Instant now = Instant.parse("2026-12-14T00:00:00Z");

    @Test
    void onlyBothFlagsRegisterSchedulerAndSingleFlagDoesNotEvenReadStorage() {
        var context = new ApplicationContextRunner().withUserConfiguration(WorkbenchCalendarScheduler.class)
                .withBean(WorkbenchCalendarProperties.class, () -> config).withBean(WorkbenchProperties.class, () -> workbench)
                .withBean(ScheduledActivityStore.class, () -> store).withBean(WorkbenchCalendarChatPort.class, () -> chat)
                .withBean(PlatformTransactionManager.class, () -> transactions);
        context.run(c -> assertThat(c).doesNotHaveBean(WorkbenchCalendarScheduler.class));
        var calendar = "financeex.workbench.calendar.enabled=true";
        var bench = "financeex.workbench.enabled=true";
        context.withPropertyValues(calendar).run(c -> assertThat(c).doesNotHaveBean(WorkbenchCalendarScheduler.class));
        context.withPropertyValues(bench).run(c -> assertThat(c).doesNotHaveBean(WorkbenchCalendarScheduler.class));
        context.withPropertyValues(calendar, bench).run(c -> assertThat(c).hasSingleBean(WorkbenchCalendarScheduler.class));

        scheduler.scan();
        config.setEnabled(true);
        scheduler.scan();
        config.setEnabled(false);
        workbench.setEnabled(true);
        scheduler.scan();
        verifyNoInteractions(store, chat, transactions);
        assertThatThrownBy(() -> config.setBatchSize(201)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void slowBatchRunsOffSchedulerThreadAndOverlappingTicksAreDropped() throws Exception {
        enable();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        when(store.scan(32)).thenAnswer(i -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return List.of();
        });
        try {
            scheduler.scan();
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            scheduler.scan();
            scheduler.scan();
            assertThat(worker.get()).isNotSameAs(Thread.currentThread());
            verify(store, times(1)).scan(32);
        } finally {
            release.countDown();
        }
    }

    @Test
    void noSendPathsAndUncertainEvidenceNeverEnterChat() {
        enable();
        when(store.scan(32)).thenReturn(List.of(key));
        when(store.lockDue(key)).thenReturn(
                due("PENDING", null, null, false, now, 0),
                due("PENDING", null, "source", false, now.minusSeconds(1000), 0),
                due("DISPATCHING", "old", "frozen", true, now.minusSeconds(1000), 1),
                due("DISPATCHING", "old", "frozen", false, now, 3));
        for (int i = 0; i < 4; i++) scheduler.runBatch();
        var captor = ArgumentCaptor.forClass(Stop.class);
        verify(store, times(4)).stop(captor.capture());
        assertThat(captor.getAllValues()).extracting(Stop::status)
                .containsExactly("FAILED", "MISSED", "VERIFYING", "FAILED");
        assertThat(captor.getAllValues().getFirst().error()).isEqualTo("MISSING_DISPATCH_SKILL");
        verifyNoInteractions(chat);
        verify(store, never()).acquire(any());
    }

    @Test
    void missingArrangerCannotAcquireOrStartAChat() {
        enable();
        when(store.scan(32)).thenReturn(List.of(key));
        when(store.lockDue(key)).thenReturn(new Due("PENDING", now, null, "agent", null, "query", "source",
                null, false, 0, 0, now));
        scheduler.runBatch();
        verify(store).stop(new Stop(key, "FAILED", "INVALID_DISPATCH_SNAPSHOT"));
        verify(store, never()).acquire(any());
        verifyNoInteractions(chat);
    }

    @Test
    void tenantMappingTakesPrecedenceAndRoutesTheExactQuestionDirectlyToTheSkill() {
        enable();
        workbench.setAgentSkillMappings(Map.of("t", Map.of("agent", "mapped")));
        when(store.scan(32)).thenReturn(List.of(key));
        when(store.lockDue(key)).thenReturn(due("PENDING", null, "source", false, now, 0));
        when(store.acquire(any())).thenReturn(1);
        when(chat.dispatch(any())).thenReturn(Result.ADMITTED);
        scheduler.runBatch();
        var captured = ArgumentCaptor.forClass(Claim.class);
        verify(chat).dispatch(captured.capture());
        var claim = captured.getValue();
        var command = claim.command(null);
        assertThat(command.targetType()).isEqualTo("DOMAIN_AGENT");
        assertThat(command.targetId()).isEqualTo("mapped");
        assertThat(command.commandId()).isEqualTo(claim.triggerId());
        assertThat(command.userId()).isEqualTo("arranger");
        assertThat(command.message()).isEqualTo("  original query  ");
        verify(store).finish(new ScheduledActivityStore.Completion(claim, "DISPATCHING", null,
                config.getResultTimeout().toMillis()));
    }

    @ParameterizedTest
    @EnumSource(value = Result.class, names = {"CHAT_ACCESS_DENIED", "HISTORY_REQUIRED"})
    void definiteAdmissionFailureKeepsItsCauseAndDoesNotRetry(Result result) {
        enable();
        when(store.scan(32)).thenReturn(List.of(key));
        when(store.lockDue(key)).thenReturn(due("PENDING", null, "source", false, now, 0));
        when(store.acquire(any())).thenReturn(1);
        when(chat.dispatch(any())).thenReturn(result);
        scheduler.runBatch();
        verify(store).finish(argThat(c -> "FAILED".equals(c.status()) && result.name().equals(c.error())
                && c.waitMillis() == 0));
    }

    @Test
    void fallbackRequiresTrustedSourceAndChatExceptionsOnlyEnterVerification() {
        enable();
        workbench.setAgentSkillMappings(Map.of("other", Map.of("agent", "foreign")));
        when(store.scan(32)).thenReturn(List.of(key));
        when(store.lockDue(key)).thenReturn(due("PENDING", null, "actual-outbound", false, now, 0));
        when(store.acquire(any())).thenReturn(1);
        when(chat.dispatch(any())).thenThrow(new IllegalStateException("connection lost"));
        scheduler.runBatch();
        var acquisition = ArgumentCaptor.forClass(ScheduledActivityStore.Acquisition.class);
        verify(store).acquire(acquisition.capture());
        assertThat(acquisition.getValue().skill()).isEqualTo("actual-outbound");
        assertThat(acquisition.getValue().source()).isEqualTo("CREATION_CHAT");
        verify(store).finish(argThat(c -> c.status().equals("VERIFYING") && c.waitMillis() == 0));
    }

    @Test
    void takeoverKeepsOriginalTargetAndStaleClaimDoesNotWriteBack() {
        enable();
        workbench.setAgentSkillMappings(Map.of("t", Map.of("agent", "new-target")));
        when(store.scan(32)).thenReturn(List.of(key));
        when(store.lockDue(key)).thenReturn(due("DISPATCHING", "original", "frozen", false, now, 1));
        when(store.acquire(any())).thenReturn(1);
        when(chat.dispatch(any())).thenReturn(Result.STALE_CLAIM);
        scheduler.runBatch();
        verify(chat).dispatch(argThat(c -> c.triggerId().equals("original") && c.dispatchSkillId().equals("frozen")
                && c.taskDetail().equals("  original query  ") && c.leaseVersion() == 2
                && c.firstSendDeadline().equals(now.plus(Duration.ofMinutes(15)))));
        verify(store, never()).finish(any());
    }

    private Due due(String status, String trigger, String skill, boolean evidence, Instant at, int attempts) {
        return new Due(status, at, trigger, "agent", "arranger", "  original query  ",
                skill, skill, evidence, attempts, attempts, now);
    }

    private void enable() {
        workbench.setEnabled(true);
        config.setEnabled(true);
    }
}
