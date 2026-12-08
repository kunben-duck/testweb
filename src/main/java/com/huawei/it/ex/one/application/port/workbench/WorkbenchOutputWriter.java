/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.port.workbench;

import com.huawei.it.ex.one.domain.workbench.WorkbenchTaskOperation;

import java.time.Instant;
import java.util.List;

public interface WorkbenchOutputWriter {
    /** Completed card-only writes have no domain-agent parser state or execution history entry. */
    String INLINE_CARD_CHECKPOINT = "{\"source\":\"step.updated\"}";

    record Key(String taskId, String operationId, String scope, String stepId, String agentId, long assignment,
               long firstFrame, Instant now) { }
    record Receipt(String hash, String ackJson) { }
    record Update(Key key, long lastFrame, long inputBytes, String content, String checkpoint, boolean finished) { }
    record StoredPart(Key key, WorkbenchOutputReader.Part part) { }
    record HumanCard(Key key, String waitEventId, String cardId, long outputSeq, long taskVersion,
                     String action, String audience, String appId, String cardType, String title,
                     String cardUrl, String dataJson) { }
    record Batch(Key key, long lastFrame, String hash, Long firstOutput, Long lastOutput, Long firstFeed,
                 Long lastFeed, String ack, String events, Instant expiresAt) { }

    WorkbenchOutputReader.Task lockTask(String taskId, boolean exclusive);
    WorkbenchOutputReader.Step lockStep(String taskId, String stepId);
    WorkbenchTaskOperation lockOperation(Key key);
    int reserve(Key key);
    Receipt receipt(Key key);
    List<String> members(String tenant, String taskId);
    int saveOperation(Update update);
    void savePart(StoredPart row);
    void saveHumanCard(HumanCard row);
    void withdrawHumanCard(HumanCard row);
    void insertBatch(Batch row);
    int advanceTask(Batch row);
    int advanceStep(Batch row);
    int prune(Instant now);
}
