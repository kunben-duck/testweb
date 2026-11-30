/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.facade.ChatSessionFacade;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository.*;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatSession;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.List;

class WorkbenchTaskConversationTest {
    final UserContext user = new UserContext("t", "u", "Owner");
    final WorkbenchConversationRepository db = mock(WorkbenchConversationRepository.class);
    final SessionRepository sessions = mock(SessionRepository.class);
    final ChatSessionFacade chats = mock(ChatSessionFacade.class);
    final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    final WorkbenchIdentityTrust identity = mock(WorkbenchIdentityTrust.class);
    WorkbenchTaskSessions links;
    final TaskKey key = new TaskKey("t", "u", "T");

    @BeforeEach
    void setup() {
        WorkbenchProperties settings = new WorkbenchProperties();
        settings.setSigningKey("a".repeat(32));
        links = new WorkbenchTaskSessions(db, chats, sessions, identity, tx,
                new WorkbenchQueryCursor(new WorkbenchTaskJson(new ObjectMapper()), settings));
        when(identity.verified()).thenReturn(true);
        when(db.lockTask(key)).thenReturn("T");
        when(db.visibleTask(key)).thenReturn(new Task("T", "u", "A", "RUNNING", 2, 1));
    }

    @Test
    void sameRequestLocksExistingSourceBeforeTaskAndNewKeysOpenIndependentSessions() {
        var source = new Link("source", "T", "SOURCE");
        when(db.findOpen(new OpenKey("t", "u", "T", "create"))).thenReturn(source);
        doReturn(session("source", "ACTIVE")).when(sessions).lockAndFindForMessageMutation("t", "u", "source");
        assertThat(links.open(user, "T", "create")).isEqualTo(new WorkbenchTaskSessions.OpenResult(false, source));
        var order = inOrder(sessions, db);
        order.verify(sessions).lockAndFindForMessageMutation("t", "u", "source");
        order.verify(db).lockTask(key);
        doReturn(session("p1", "ACTIVE"), session("p2", "ACTIVE")).when(chats).createSession(user, "任务对话", null);
        assertThat(links.open(user, "T", "one").session()).isEqualTo(new Link("p1", "T", "PERSONAL"));
        assertThat(links.open(user, "T", "two").session()).isEqualTo(new Link("p2", "T", "PERSONAL"));
        verify(db).insertPersonal(new NewLink("t", "u", "T", "p1", "one", Instant.EPOCH));
        verify(db).insertPersonal(new NewLink("t", "u", "T", "p2", "two", Instant.EPOCH));
        verify(db, times(2)).audit(argThat(a -> Instant.EPOCH.equals(a.occurredAt())));
    }

    @Test
    void concurrentWinnerIsRelockedInFreshTransactionAndNoOrphanIsCreated() {
        var winner = new Link("p1", "T", "PERSONAL");
        when(db.findOpen(any())).thenReturn(null, winner, winner);
        doReturn(session("p1", "ACTIVE")).when(sessions).lockAndFindForMessageMutation("t", "u", "p1");
        assertThat(links.open(user, "T", "same")).isEqualTo(new WorkbenchTaskSessions.OpenResult(false, winner));
        verify(tx, times(2)).commit(any());
        verifyNoInteractions(chats);
        verify(db, never()).insertPersonal(any());
    }

    @Test
    void auditFailureRollsBackSessionCreationAndLostMembershipNeverCreatesSession() {
        doReturn(session("p", "ACTIVE")).when(chats).createSession(user, "任务对话", null);
        when(db.audit(any())).thenThrow(new IllegalStateException("insert failed"));
        assertThatThrownBy(() -> links.open(user, "T", "key")).hasMessage("insert failed");
        verify(tx).rollback(any());
        when(db.visibleTask(key)).thenReturn(null);
        assertThatThrownBy(() -> links.open(user, "T", "other")).hasMessage("TASK_RESOURCE_NOT_FOUND");
        verify(chats, times(1)).createSession(any(), any(), any());
    }

    @Test
    void signedCursorIsPrivateAndRetainsPositionAfterOriginalSessionDeleted() {
        var first = new PageItem("s1", "T", "SOURCE", Instant.EPOCH);
        when(db.page(new PageKey("t", "u", "T", null, null, 2)))
                .thenReturn(List.of(first, new PageItem("p2", "T", "PERSONAL", Instant.EPOCH)));
        var page = links.list(user, "T", null, 1);
        assertThat(page.items()).containsExactly(first.link());
        links.list(user, "T", page.nextCursor(), 1);
        verify(db).page(new PageKey("t", "u", "T", "s1", Instant.EPOCH.toString(), 2));
        var other = new UserContext("t", "participant", "Member");
        doReturn(db.visibleTask(key)).when(db).visibleTask(new TaskKey("t", "participant", "T"));
        assertThatThrownBy(() -> links.list(other, "T", page.nextCursor(), 1)).hasMessage("INVALID_cursor");
    }

    @Test
    void rejectsDeletedAndUntrustedSessions() {
        doReturn(session("gone", "DELETED")).when(sessions).lockAndFindForMessageMutation("t", "u", "gone");
        assertThatThrownBy(() -> links.lockLive(user, "gone")).hasMessage("TASK_RESOURCE_NOT_FOUND");
        when(identity.verified()).thenReturn(false);
        assertThatThrownBy(() -> links.open(user, "T", "id")).hasMessage("VERIFIED_USER_IDENTITY_REQUIRED");
    }

    private ChatSession session(String id, String status) {
        ChatSession session = mock(ChatSession.class);
        when(session.id()).thenReturn(id);
        when(session.status()).thenReturn(status);
        when(session.createdAt()).thenReturn(Instant.EPOCH);
        return session;
    }
}
