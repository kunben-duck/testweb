/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.workbench;

import java.util.List;

public interface WorkbenchConversationRepository {
    record TaskKey(String tenant, String user, String taskId) { }
    record SessionKey(String tenant, String user, String sessionId) { }
    record OpenKey(String tenant, String user, String taskId, String requestId) { }
    record PageKey(String tenant, String user, String taskId, String cursor, String createdAt, int limit) { }
    record PageItem(String sessionId, String taskId, String relationType, java.time.Instant createdAt) {
        public Link link() { return new Link(sessionId, taskId, relationType); }
    }
    record NewLink(String tenant, String user, String taskId, String sessionId, String requestId,
                   java.time.Instant occurredAt) { }
    record RunKey(String tenant, String user, String sessionId, String runId) { }
    record ReferenceKey(String sessionId, String runId, String taskId) { }
    record AuditWrite(String auditId, String taskId, String user, String objectType, String objectId,
                      String action, String requestId, String runId, String outcome, String detail,
                      java.time.Instant occurredAt) { }

    record Link(String sessionId, String taskId, String relationType) { }
    record Task(String taskId, String ownerId, String agentId, String status, long taskVersion,
                long assignmentVersion) { }
    record Control(String runId, String taskId, String action, String requestId, String detail,
                   boolean unexpired) { }
    record Start(long sequence, java.time.Instant createdAt, String messageId) { }

    Link findOpen(OpenKey key);

    Link findLink(SessionKey key);

    String lockTask(TaskKey key);

    Task visibleTask(TaskKey key);

    List<PageItem> page(PageKey key);

    int insertPersonal(NewLink key);

    int unlinkDeleted(SessionKey key);

    int audit(AuditWrite key);

    Control priorControl(OpenKey key);

    Control runControl(RunKey key);

    Start firstEvent(RunKey key);

    int sourceMatches(ReferenceKey key);
}
