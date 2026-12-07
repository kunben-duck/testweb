/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.workbench;

import static com.huawei.it.ex.one.domain.workbench.WorkbenchStatus.COMPLETED;
import static com.huawei.it.ex.one.domain.workbench.WorkbenchStatus.FAILED;
import static com.huawei.it.ex.one.domain.workbench.WorkbenchStatus.PAUSED;
import static com.huawei.it.ex.one.domain.workbench.WorkbenchStatus.PENDING;
import static com.huawei.it.ex.one.domain.workbench.WorkbenchStatus.RUNNING;
import static com.huawei.it.ex.one.domain.workbench.WorkbenchStatus.SKIPPED;
import static com.huawei.it.ex.one.domain.workbench.WorkbenchStatus.TERMINATED;
import static com.huawei.it.ex.one.domain.workbench.WorkbenchStatus.WAITING_HUMAN;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

class WorkbenchDomainRulesTest {
    @Test
    void wireKindsCheckCurrentDelegationForStepUpdatesAndCardReceipts() {
        var task = new WorkbenchTask("owner", "lead", RUNNING, 5, 2);
        var current = new WorkbenchStep(RUNNING, Set.of("worker"), 2);
        var stale = new WorkbenchStep(RUNNING, Set.of("worker"), 1);
        assertThat(WorkbenchChangeKind.values()).extracting(WorkbenchChangeKind::wireType)
                .containsExactlyInAnyOrder("task.updated", "task.assigned", "task.deleted", "group.upsert",
                        "group.removed", "step.upsert", "step.updated", "step.removed", "step.card_handled");
        for (var kind : WorkbenchChangeKind.values()) {
            assertThat(WorkbenchChangeKind.fromWireType(kind.wireType())).contains(kind);
            assertThat(kind.mayReport(task, "lead", null)).isEqualTo(kind != WorkbenchChangeKind.STEP_CARD_HANDLED);
            assertThat(kind.mayReport(task, "worker", current)).isEqualTo(
                    kind == WorkbenchChangeKind.STEP_UPDATED || kind == WorkbenchChangeKind.STEP_CARD_HANDLED);
            assertThat(kind.mayReport(task, "worker", stale)).isFalse();
            assertThat(kind.mayReport(task, "worker", null)).isFalse();
        }
        assertThat(WorkbenchChangeKind.fromWireType("step.UPDATED")).isEmpty();
        assertThat(WorkbenchChangeKind.fromWireType("task.created")).isEmpty();
    }

    @Test
    void taskAndStepTransitionsMatchBothDesignMatrices() {
        var transitions = Map.of(PENDING, Set.of(RUNNING, TERMINATED),
                RUNNING, Set.of(WAITING_HUMAN, PAUSED, FAILED, COMPLETED, TERMINATED),
                PAUSED, Set.of(RUNNING, FAILED, TERMINATED), WAITING_HUMAN, Set.of(RUNNING, FAILED, TERMINATED),
                FAILED, Set.of(RUNNING, TERMINATED));
        for (var from : WorkbenchStatus.values()) {
            for (var to : WorkbenchStatus.values()) {
                boolean allowed = from == to || transitions.getOrDefault(from, Set.of()).contains(to);
                if (from != SKIPPED) {
                    assertThat(from.allows(to, false)).as("task %s -> %s", from, to).isEqualTo(allowed);
                }
                boolean skip = to == SKIPPED && (from == PENDING || from == FAILED);
                assertThat(from.allows(to, true)).as("step %s -> %s", from, to).isEqualTo(allowed || skip);
            }
        }
    }

    @Test
    void handoffChangesOnlyAssignmentAndDoesNotCarryStepGrant() {
        var task = new WorkbenchTask("owner", "lead", RUNNING, 8, 2);
        var step = new WorkbenchStep(RUNNING, Set.of("executor"), 2);
        assertThat(task.current(8, 2)).isTrue();
        assertThat(task.current(7, 2)).isFalse();
        assertThat(task.current(8, 1)).isFalse();
        assertThat(task.assign("lead")).isEqualTo(2);
        assertThat(task.assign("successor")).isEqualTo(3);
        assertThat(step.delegatedTo("executor", 2)).isTrue();
        assertThat(step.delegatedTo("executor", 3)).isFalse();
        assertThat(step.delegatedTo("other", 2)).isFalse();
    }

    @Test
    void removalSummaryAndFinalSettlementAreIndependentChecks() {
        for (var status : WorkbenchStatus.values()) {
            var step = new WorkbenchStep(status, Set.of(), 1);
            boolean terminal = Set.of(COMPLETED, SKIPPED, TERMINATED).contains(status);
            assertThat(step.mayRemove(false)).as("%s without history", status).isEqualTo(terminal || status == PENDING);
            assertThat(step.mayRemove(true)).as("%s with history", status).isEqualTo(terminal);
        }
        var step = new WorkbenchStep(RUNNING, Set.of(), 1);
        assertThat(step.canFinish("result", false)).isTrue();
        assertThat(step.canFinish("  ", false)).isFalse();
        assertThat(step.canFinish("result", true)).isFalse();
        assertThat(new WorkbenchTask.Settlement(List.of(), List.of("planning-op")).complete()).isFalse();
        assertThat(new WorkbenchTask.Settlement(List.of("pending"), List.of()).complete()).isFalse();
        assertThat(new WorkbenchTask.Settlement(List.of(), List.of()).complete()).isTrue();
    }

    @Test
    void planRevisesEachStepOncePerBatch() {
        var batch = new WorkbenchPlan();
        assertThat(batch.revision("s1", 3)).isEqualTo(4);
        assertThat(batch.revision("s2", 0)).isEqualTo(1);
        assertThat(batch.revision("s1", 4)).isEqualTo(4);
        assertThat(new WorkbenchPlan().revision("s1", 4)).isEqualTo(5);
        batch.removeGroup("g1");
        batch.removeGroup("g1");
        assertThat(batch.groupsRequiringEmptyCheck()).containsExactly("g1");
    }

    @Test
    void operationIdentityAndFrameNumberSurviveWaitsButCannotReopenTerminalWork() {
        var op = new WorkbenchTaskOperation("STEP", "s1", "agent", 2, "RUNNING", 3, 80, "{}");
        assertThat(op.ownedBy("STEP", "s1", "agent", 2)).isTrue();
        assertThat(op.ownedBy("STEP", "s2", "agent", 2)).isFalse();
        assertThat(op.ownedBy("STEP", "s1", "agent", 3)).isFalse();
        assertThat(op.expectedFrame()).isEqualTo(4);
        assertThat(op.bytesAfter(11)).isEqualTo(91);
        assertThatThrownBy(() -> op.bytesAfter(Long.MAX_VALUE)).isInstanceOf(ArithmeticException.class);
        assertThat(op.accepts("RUNNING", "WAITING_HUMAN")).isTrue();
        assertThat(op.accepts("PAUSED", "RUNNING")).isTrue();
        assertThat(op.accepts("RUNNING", "TERMINATED")).isFalse();
        assertThat(op.accepts("TERMINATED", "RUNNING")).isFalse();
        var unopened = new WorkbenchTaskOperation("STEP", "s1", "agent", 2, "RUNNING", 0, 0, "{}");
        assertThat(unopened.accepts("RUNNING", "WAITING_HUMAN")).isFalse();
        var planning = new WorkbenchTaskOperation("TASK", null, "agent", 2, "RUNNING", 0, 0, "{}");
        assertThat(planning.accepts("PENDING", null)).isTrue();
        assertThat(planning.accepts("PAUSED", null)).isFalse();
    }
}
