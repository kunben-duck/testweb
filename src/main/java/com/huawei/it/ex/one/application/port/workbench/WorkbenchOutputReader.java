/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.port.workbench;

import java.time.Instant;
import java.util.List;

public interface WorkbenchOutputReader {
    record Task(String appId, String responsibleAgentId, String status, long assignmentVersion, long feedSeq,
                long outputSeq, String ownerId, long taskVersion, String tenantId) { }
    record Step(String status, long outputSeq, String executors, long assignment, Instant removedAt) { }

    record Part(String operationId, int partOrder, String partType, String sourceType, String contentText,
                String title, String status, String channel, String displayHint, boolean visible, String payloadJson) { }
    record Card(String operationId, String agentId, long assignment, String payloadJson) { }
    record CardBoundary(String waitEventId, long invalidatedAt) { }
    record Range(String taskId, String stepId, long after, long through, Instant now) { }
    record Batch(String operationId, long firstOutput, long lastOutput, long firstOffset, long lastOffset,
                 String eventsJson) { }

    Task visibleTask(String tenant, String user, String taskId);
    Step step(String taskId, String stepId);
    List<Part> parts(String taskId, String stepId, List<String> operations);
    Card latestCard(String taskId, String stepId, String cardId);
    boolean handledCard(String taskId, String stepId, String waitEventId, String cardId);
    CardBoundary cardBoundary(String taskId, String stepId);
    List<Batch> outputRange(Range range);
}
