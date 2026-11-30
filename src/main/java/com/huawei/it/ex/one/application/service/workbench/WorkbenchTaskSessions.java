/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.facade.ChatSessionFacade;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository.*;
import com.huawei.it.ex.one.domain.auth.UserContext;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
public class WorkbenchTaskSessions {
    private final WorkbenchConversationRepository store;
    private final ChatSessionFacade chats;
    private final SessionRepository sessions;
    private final WorkbenchIdentityTrust identity;
    private final TransactionTemplate transactions;
    private final WorkbenchQueryCursor cursors;

    public WorkbenchTaskSessions(WorkbenchConversationRepository store, @Lazy ChatSessionFacade chats,
            SessionRepository sessions, WorkbenchIdentityTrust identity, PlatformTransactionManager manager,
            WorkbenchQueryCursor cursors) {
        this.store = store;
        this.chats = chats;
        this.sessions = sessions;
        this.identity = identity;
        this.cursors = cursors;
        this.transactions = new TransactionTemplate(manager);
    }

    public record OpenResult(boolean created, Link session) { }
    public record SessionPage(List<Link> items, String nextCursor) { }

    public void requireVerified() {
        if (!identity.verified()) throw new WorkbenchTaskFault(403, "VERIFIED_USER_IDENTITY_REQUIRED");
    }

    boolean verified() { return identity.verified(); }

    public OpenResult open(UserContext user, String taskId, String requestId) {
        requireVerified();
        if (requestId == null || requestId.isBlank() || requestId.length() > 128) throw WorkbenchTaskJson.bad("requestId");
        var key = new OpenKey(user.tenantId(), user.ownerUserId(), taskId, requestId);
        for (int attempt = 0; attempt < 3; attempt++) {
            OpenResult result = transactions.execute(status -> openAttempt(user, key));
            if (result != null) return result;
        }
        throw WorkbenchTaskJson.conflict("SESSION_LINK_CHANGED");
    }

    private OpenResult openAttempt(UserContext user, OpenKey key) {
        Link selected = store.findOpen(key);
        if (selected != null) lockLive(user, selected.sessionId());
        requireVisible(user, key.taskId(), true);
        Link current = store.findOpen(key);
        // A concurrent opener won. Release the task lock before locking its existing session.
        if (!java.util.Objects.equals(selected, current)) return null;
        if (current != null) return new OpenResult(false, current);
        var created = chats.createSession(user, "任务对话", null);
        String id = created.id();
        store.insertPersonal(new NewLink(key.tenant(), key.user(), key.taskId(), id, key.requestId(), created.createdAt()));
        store.audit(new AuditWrite(WorkbenchTaskJson.newId("audit"), key.taskId(), key.user(), "SESSION", id,
                "OPEN_SESSION", key.requestId(), null, "APPLIED", "{}", created.createdAt()));
        return new OpenResult(true, new Link(id, key.taskId(), "PERSONAL"));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SessionPage list(UserContext user, String taskId, String cursor, int limit) {
        requireVerified();
        requireVisible(user, taskId, false);
        if (limit < 1 || limit > 200) throw WorkbenchTaskJson.bad("limit");
        String scope = cursors.binding(user, "sessions", java.util.Map.of("taskId", taskId));
        var after = cursors.decode(scope, cursor);
        var rows = store.page(new PageKey(user.tenantId(), user.ownerUserId(), taskId,
                after == null ? null : after.id(), after == null ? null : after.value(), limit + 1));
        var items = rows.stream().limit(limit).map(PageItem::link).toList();
        if (rows.size() <= limit) return new SessionPage(items, null);
        var last = rows.get(limit - 1);
        return new SessionPage(items, cursors.encode(scope,
                new WorkbenchQueryCursor.Position(last.sessionId(), last.createdAt().toString())));
    }

    public void unlinkDeleted(UserContext user, String session) {
        store.unlinkDeleted(new SessionKey(user.tenantId(), user.ownerUserId(), session));
    }

    void lockLive(UserContext user, String id) {
        try {
            if (!"DELETED".equals(sessions.lockAndFindForMessageMutation(user.tenantId(), user.ownerUserId(), id).status())) return;
        } catch (IllegalArgumentException missing) {
            throw WorkbenchTaskJson.missing();
        }
        throw WorkbenchTaskJson.missing();
    }

    Task requireVisible(UserContext user, String taskId, boolean lock) {
        var key = new TaskKey(user.tenantId(), user.ownerUserId(), taskId);
        if (lock && store.lockTask(key) == null) throw WorkbenchTaskJson.missing();
        Task task = store.visibleTask(key);
        if (task == null) throw WorkbenchTaskJson.missing();
        return task;
    }

    Task linked(UserContext user, String sessionId, boolean lockTask) {
        Link link = store.findLink(new SessionKey(user.tenantId(), user.ownerUserId(), sessionId));
        if (link == null) throw WorkbenchTaskJson.missing();
        if (link.taskId() == null) return null;
        requireVerified();
        return requireVisible(user, link.taskId(), lockTask);
    }
}
