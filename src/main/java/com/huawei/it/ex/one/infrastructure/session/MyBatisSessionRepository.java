/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.session;

import com.huawei.it.ex.one.application.integration.conversation.SessionAppCategory;
import com.huawei.it.ex.one.application.integration.conversation.SessionListFilter;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.conversation.SessionSearchTimeoutException;
import com.huawei.it.ex.one.common.error.SystemErrorCode;
import com.huawei.it.ex.one.common.error.SystemErrorLogEntry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.ChatSessionNumberPage;
import com.huawei.it.ex.one.domain.chat.ChatSessionPage;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;

/**
 * 聊天会话数据库事实源实现。
 */
@Repository
public class MyBatisSessionRepository implements SessionRepository {
    private static final AppLogger log = AppLoggerFactory.getLogger(MyBatisSessionRepository.class);
    private static final String CURSOR_SEPARATOR = "|";
    private static final String CURSOR_VERSION_V2 = "v2";
    private static final String CURSOR_VERSION_V3 = "v3";
    private static final String CURSOR_VERSION_V4 = "v4";
    private static final String CURSOR_VERSION_V5 = "v5";
    private static final String CURSOR_VERSION_V6 = "v6";
    private static final String APP_ID_FILTER_MISMATCH = "cursor 与当前 appId 过滤条件不一致";
    private static final String TITLE_FILTER_MISMATCH = "cursor 与当前 title 过滤条件不一致";
    private static final String CHANNEL_FILTER_MISMATCH = "cursor 与当前 channel 过滤条件不一致";
    private static final String APP_SCOPE_FILTER_MISMATCH = "cursor 与当前 appScope 过滤条件不一致";
    private static final String KEYWORD_FILTER_MISMATCH = "cursor 与当前 keyword 过滤条件不一致";

    private final ChatSessionMapper mapper;
    private final SessionPageKeywordSearchExecutor keywordSearchExecutor;

    public MyBatisSessionRepository(ChatSessionMapper mapper) {
        this(mapper, new SessionPageKeywordSearchExecutor(mapper));
    }

    @Autowired
    public MyBatisSessionRepository(
            ChatSessionMapper mapper, SessionPageKeywordSearchExecutor keywordSearchExecutor) {
        this.mapper = mapper;
        this.keywordSearchExecutor = keywordSearchExecutor;
    }

    @Override
    public Optional<ChatSession> findById(String sessionId) {
        return Optional.ofNullable(mapper.findById(sessionId)).map(this::toDomain);
    }

    @Override
    public Optional<ChatSession> findByTenantIdAndUserIdAndId(String tenantId, String userId, String sessionId) {
        return Optional.ofNullable(mapper.findByOwnerAndId(tenantId, userId, sessionId)).map(this::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ChatSession lockAndFindForMessageMutation(String tenantId, String userId, String sessionId) {
        return Optional.ofNullable(mapper.findByOwnerAndIdForUpdate(tenantId, userId, sessionId))
                .map(this::toDomain)
                .orElseThrow(() -> new IllegalArgumentException(
                        "会话不存在或不属于当前用户: " + sessionId));
    }

    @Override
    public List<ChatSession> findByTenantIdAndUserId(String tenantId, String userId) {
        return mapper.findByOwner(tenantId, userId).stream().map(this::toDomain).toList();
    }

    @Override
    public List<SessionAppCategory> findAppsByTenantIdAndUserId(String tenantId, String userId) {
        return findAppsByTenantIdAndUserId(tenantId, userId, null);
    }

    @Override
    public List<SessionAppCategory> findAppsByTenantIdAndUserId(
            String tenantId, String userId, String channel) {
        return mapper.findAppsByOwner(tenantId, userId, normalize(channel)).stream()
                .map(row -> new SessionAppCategory(row.getAppId(), row.getAppName()))
                .toList();
    }

    @Override
    public ChatSessionPage pageByTenantIdAndUserId(String tenantId, String userId, String cursor, int limit) {
        return pageByTenantIdAndUserId(tenantId, userId, SessionListFilter.empty(), cursor, limit);
    }

    @Override
    public ChatSessionPage pageByTenantIdAndUserId(String tenantId, String userId, String appId,
                                                   String cursor, int limit) {
        return pageByTenantIdAndUserId(
                tenantId, userId, new SessionListFilter(appId, null), cursor, limit);
    }

    @Override
    public ChatSessionPage pageByTenantIdAndUserId(
            String tenantId, String userId, SessionListFilter filter, String cursor, int limit) {
        String appId = filter == null ? null : filter.appId();
        String title = filter == null ? null : filter.title();
        String channel = filter == null ? null : filter.channel();
        String normalizedAppId = normalize(appId);
        String normalizedTitle = normalizeTitle(title);
        String normalizedChannel = normalize(channel);
        String normalizedKeyword = normalizeTitle(filter == null ? null : filter.keyword());
        SessionListFilter normalizedFilter = new SessionListFilter(
                normalizedAppId, normalizedTitle, normalizedChannel,
                filter == null ? null : filter.appScope(), normalizedKeyword);
        boolean mainSiteOnly = filter != null && filter.mainSiteOnly();
        Cursor decoded = decodeCursor(cursor, normalizedFilter);
        int pageSize = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 200));
        SessionPageKeywordSearchExecutor.CursorQuery query = new SessionPageKeywordSearchExecutor.CursorQuery(
                tenantId, userId, normalizedAppId, SessionPageKeywordSearchExecutor.containsPattern(normalizedTitle),
                normalizedKeyword,
                normalizedChannel, mainSiteOnly, decoded.updatedAt(), decoded.id(), pageSize + 1);
        SessionPageKeywordSearchExecutor.Result result = queryCursorPage(query);
        List<ChatSession> rows = result.rows().stream()
                .map(this::toDomain)
                .toList();
        boolean hasMore = rows.size() > pageSize;
        List<ChatSession> items = hasMore ? rows.subList(0, pageSize) : rows;
        String nextCursor = hasMore
                ? encodeCursor(items.get(items.size() - 1), normalizedFilter)
                : null;
        return new ChatSessionPage(items, nextCursor, result.matches());
    }

    private SessionPageKeywordSearchExecutor.Result queryCursorPage(SessionPageKeywordSearchExecutor.CursorQuery query) {
        if (query.keyword() == null) {
            List<ChatSessionRow> rows = mapper.findPageByOwner(
                    query.tenantId(), query.userId(), query.appId(), query.titlePattern(), null,
                    query.channel(), query.mainSiteOnly(), query.cursorUpdatedAt(), query.cursorId(), query.limit());
            return new SessionPageKeywordSearchExecutor.Result(0, rows, Map.of());
        }
        try {
            return keywordSearchExecutor.searchCursor(query);
        } catch (RuntimeException ex) {
            throw searchFailure(ex, "chat-session.cursor.keyword-search");
        }
    }

    @Override
    public ChatSessionNumberPage pageNumberByTenantIdAndUserId(String tenantId, String userId,
                                                               int curPage, int pageSize) {
        return pageNumberByTenantIdAndUserId(
                tenantId, userId, SessionListFilter.empty(), curPage, pageSize);
    }

    @Override
    public ChatSessionNumberPage pageNumberByTenantIdAndUserId(String tenantId, String userId, String appId,
                                                               int curPage, int pageSize) {
        return pageNumberByTenantIdAndUserId(
                tenantId, userId, new SessionListFilter(appId, null), curPage, pageSize);
    }

    @Override
    public ChatSessionNumberPage pageNumberByTenantIdAndUserId(
            String tenantId, String userId, SessionListFilter filter, int curPage, int pageSize) {
        String appId = filter == null ? null : filter.appId();
        String keyword = filter == null ? null : filter.keyword();
        String channel = filter == null ? null : filter.channel();
        int normalizedPage = Math.max(1, curPage);
        int normalizedSize = Math.max(1, Math.min(pageSize <= 0 ? 20 : pageSize, 200));
        String normalizedAppId = normalize(appId);
        String normalizedKeyword = normalizeTitle(keyword);
        String normalizedChannel = normalize(channel);
        boolean mainSiteOnly = filter != null && filter.mainSiteOnly();
        long offset = (long) (normalizedPage - 1) * normalizedSize;
        SessionPageKeywordSearchExecutor.Query query = new SessionPageKeywordSearchExecutor.Query(
                tenantId, userId, normalizedAppId, normalizedKeyword, normalizedChannel,
                mainSiteOnly, normalizedSize, offset);
        SessionPageKeywordSearchExecutor.Result result = normalizedKeyword == null
                ? queryNumberPage(query)
                : searchNumberPage(query);
        long totalPages = result.totalRows() == 0
                ? 0
                : (result.totalRows() + normalizedSize - 1) / normalizedSize;
        List<ChatSession> items = result.rows().stream()
                .map(this::toDomain)
                .toList();
        return new ChatSessionNumberPage(
                items, normalizedPage, normalizedSize, result.totalRows(), totalPages, result.matches());
    }

    private SessionPageKeywordSearchExecutor.Result queryNumberPage(
            SessionPageKeywordSearchExecutor.Query query) {
        long totalRows = mapper.countPageByOwner(
                query.tenantId(), query.userId(), query.appId(), null,
                query.channel(), query.mainSiteOnly());
        List<ChatSessionRow> rows = totalRows == 0 || query.offset() >= totalRows
                ? List.of()
                : mapper.findNumberPageByOwner(
                        query.tenantId(), query.userId(), query.appId(), null,
                        query.channel(), query.mainSiteOnly(), query.limit(), query.offset());
        return new SessionPageKeywordSearchExecutor.Result(totalRows, rows, Map.of());
    }

    private SessionPageKeywordSearchExecutor.Result searchNumberPage(
            SessionPageKeywordSearchExecutor.Query query) {
        try {
            return keywordSearchExecutor.search(query);
        } catch (RuntimeException ex) {
            throw searchFailure(ex, "chat-session.page.keyword-search");
        }
    }

    private RuntimeException searchFailure(RuntimeException failure, String operation) {
        if (!isQueryTimeout(failure)) {
            return failure;
        }
        log.warn(SystemErrorLogEntry.builder(SystemErrorCode.DATABASE_QUERY_TIMEOUT,
                        "Session keyword search database query timed out")
                .operation(operation)
                .attribute("failureType", failure.getClass().getName())
                .build());
        return new SessionSearchTimeoutException("会话关键字搜索超时，请稍后重试", failure);
    }

    private boolean isQueryTimeout(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof QueryTimeoutException
                    || current instanceof TransactionTimedOutException
                    || current instanceof SQLTimeoutException
                    || current instanceof SQLException sqlException
                    && "57014".equals(sqlException.getSQLState())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    @Override
    public ChatSession save(ChatSession session) {
        ChatSessionRow row = toRow(session);
        if (session.hidden()) {
            // 主动首问是严格新建，不能用重复主键回退 UPDATE 覆盖已有会话。
            if (mapper.insert(row) != 1) {
                throw new IllegalStateException("主动会话创建失败");
            }
            return session;
        }
        int updated = mapper.update(row);
        if (updated == 0) {
            try {
                mapper.insert(row);
            } catch (DuplicateKeyException ex) {
                // 并发创建同一会话时，另一事务可能先插入成功；此时回退为更新，避免依赖 具体数据库专有 upsert。
                mapper.update(row);
            }
        }
        return session;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public ChatSession promoteToMainSite(ChatSession lockedSession) {
        int updated = mapper.promoteToMainSite(
                lockedSession.tenantId(), lockedSession.userId(), lockedSession.id());
        if (updated != 1) {
            throw new IllegalStateException("会话转主站条件不再满足: " + lockedSession.id());
        }
        ChatSessionRow row = toRow(lockedSession);
        row.setAppId(null);
        row.setAppName(null);
        return toDomain(row);
    }

    @Override
    public ChatSession touch(ChatSession session, Instant updatedAt) {
        int updated = mapper.touch(session.tenantId(), session.userId(), session.id(), updatedAt);
        if (updated != 1) {
            throw new IllegalArgumentException("会话不存在或不属于当前用户: " + session.id());
        }
        return copySession(session, session.title(), session.metadataJson(), updatedAt);
    }

    @Override
    public ChatSession updateTitleWithoutTouch(ChatSession session, String title, String metadataJson) {
        int updated = mapper.updateTitleWithoutTouch(
                session.tenantId(), session.userId(), session.id(), title, metadataJson);
        if (updated != 1) {
            throw new IllegalStateException("会话标题更新条件不再满足: " + session.id());
        }
        return copySession(session, title, metadataJson, session.updatedAt());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockForMessageMutation(String tenantId, String userId, String sessionId) {
        Long current = mapper.lockNodeOrder(tenantId, userId, sessionId);
        if (current == null) {
            throw new IllegalArgumentException("会话不存在或不属于当前用户: " + sessionId);
        }
    }

    @Override
    @Transactional
    public long nextNodeOrder(String tenantId, String userId, String sessionId) {
        Long current = mapper.lockNodeOrder(tenantId, userId, sessionId);
        if (current == null) {
            throw new IllegalArgumentException("会话不存在或不属于当前用户: " + sessionId);
        }
        long next = current + 1;
        mapper.updateNodeOrder(tenantId, userId, sessionId, next, Instant.now());
        return next;
    }

    @Override
    public void updateCurrentLeaf(String tenantId, String userId, String sessionId, String leafMessageId) {
        int updated = mapper.updateCurrentLeaf(tenantId, userId, sessionId, leafMessageId, Instant.now());
        if (updated == 0) {
            throw new IllegalArgumentException("会话不存在或不属于当前用户: " + sessionId);
        }
    }

    @Override
    public void advanceLatestMessageSeq(String tenantId, String userId, String sessionId, long messageSeq) {
        if (messageSeq < 0L) {
            throw new IllegalArgumentException("messageSeq 不能小于 0");
        }
        if (mapper.advanceLatestMessageSeq(tenantId, userId, sessionId, messageSeq) == 0) {
            throw new IllegalArgumentException("会话不存在或不属于当前用户: " + sessionId);
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean reveal(String tenantId, String userId, String sessionId, long messageSeq) {
        return mapper.reveal(tenantId, userId, sessionId, messageSeq) == 1;
    }

    @Override
    public ChatSession markReadThrough(String tenantId, String userId, String sessionId, long readThroughSeq) {
        if (readThroughSeq < 0L) {
            throw new IllegalArgumentException("readThroughSeq 不能小于 0");
        }
        if (mapper.markReadThrough(tenantId, userId, sessionId, readThroughSeq) == 0) {
            throw new IllegalArgumentException("会话不存在或不属于当前用户: " + sessionId);
        }
        return findByTenantIdAndUserIdAndId(tenantId, userId, sessionId)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或不属于当前用户: " + sessionId));
    }

    private ChatSession toDomain(ChatSessionRow row) {
        return new ChatSession(row.getId(), row.getTenantId(), row.getUserId(), row.getTitle(), row.getStatus(),
                row.getChannel(), row.getAppId(), row.getAppName(), row.getCurrentLeafMessageId(), row.getRootSessionId(),
                row.getBranchSourceSessionId(), row.getBranchSourceMessageId(), row.getLastNodeOrder(),
                row.getLatestMessageSeq() == null ? 0L : row.getLatestMessageSeq(),
                row.getLastReadSeq() == null ? 0L : row.getLastReadSeq(), row.getMetadataJson(),
                row.getCreatedAt() == null ? Instant.EPOCH : row.getCreatedAt(),
                row.getUpdatedAt() == null ? Instant.EPOCH : row.getUpdatedAt(), "0".equals(row.getVisibleFlag()));
    }

    private ChatSessionRow toRow(ChatSession session) {
        ChatSessionRow row = new ChatSessionRow();
        row.setId(session.id());
        row.setTenantId(session.tenantId());
        row.setUserId(session.userId());
        row.setTitle(session.title());
        row.setStatus(session.status());
        row.setVisibleFlag(session.hidden() ? "0" : "1");
        row.setChannel(session.channel());
        row.setAppId(session.appId());
        row.setAppName(session.appName());
        row.setCurrentLeafMessageId(session.currentLeafMessageId());
        row.setRootSessionId(session.rootSessionId());
        row.setBranchSourceSessionId(session.branchSourceSessionId());
        row.setBranchSourceMessageId(session.branchSourceMessageId());
        row.setLastNodeOrder(session.lastNodeOrder());
        row.setLatestMessageSeq(session.latestMessageSeq());
        row.setLastReadSeq(session.lastReadSeq());
        row.setMetadataJson(session.metadataJson());
        row.setCreatedAt(session.createdAt());
        row.setUpdatedAt(session.updatedAt());
        return row;
    }

    private ChatSession copySession(
            ChatSession session, String title, String metadataJson, Instant updatedAt) {
        return new ChatSession(
                session.id(), session.tenantId(), session.userId(), title, session.status(), session.channel(),
                session.appId(), session.appName(), session.currentLeafMessageId(), session.rootSessionId(),
                session.branchSourceSessionId(), session.branchSourceMessageId(), session.lastNodeOrder(),
                session.latestMessageSeq(), session.lastReadSeq(), metadataJson, session.createdAt(), updatedAt,
                session.hidden());
    }

    private String encodeCursor(ChatSession session, SessionListFilter filter) {
        String appScope = filter.appScope() == null ? null : filter.appScope().name();
        if (filter.keyword() == null) {
            return encodeCursor(session, filter.appId(), filter.title(), filter.channel(), appScope);
        }
        // 搜索词和原过滤条件一起绑定，禁止换词后从旧位置继续翻页。
        String raw = CURSOR_VERSION_V6 + CURSOR_SEPARATOR + encodeFilter(appScope) + CURSOR_SEPARATOR
                + encodeFilter(filter.appId()) + CURSOR_SEPARATOR + encodeFilter(filter.title()) + CURSOR_SEPARATOR
                + encodeFilter(filter.channel()) + CURSOR_SEPARATOR + encodeFilter(filter.keyword()) + CURSOR_SEPARATOR
                + session.updatedAt() + CURSOR_SEPARATOR + session.id();
        return Base64.getUrlEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private String encodeCursor(
            ChatSession session, String appId, String title, String channel, String appScope) {
        String raw;
        if (appScope != null) {
            raw = CURSOR_VERSION_V5 + CURSOR_SEPARATOR + encodeFilter(appScope) + CURSOR_SEPARATOR
                    + encodeFilter(appId) + CURSOR_SEPARATOR + encodeFilter(title) + CURSOR_SEPARATOR
                    + encodeFilter(channel) + CURSOR_SEPARATOR + session.updatedAt() + CURSOR_SEPARATOR
                    + session.id();
        } else if (channel != null) {
            raw = CURSOR_VERSION_V4 + CURSOR_SEPARATOR + encodeFilter(appId) + CURSOR_SEPARATOR
                    + encodeFilter(title) + CURSOR_SEPARATOR + encodeFilter(channel) + CURSOR_SEPARATOR
                    + session.updatedAt() + CURSOR_SEPARATOR + session.id();
        } else if (title == null) {
            raw = CURSOR_VERSION_V2 + CURSOR_SEPARATOR + encodeFilter(appId) + CURSOR_SEPARATOR
                    + session.updatedAt() + CURSOR_SEPARATOR + session.id();
        } else {
            raw = CURSOR_VERSION_V3 + CURSOR_SEPARATOR + encodeFilter(appId) + CURSOR_SEPARATOR
                    + encodeFilter(title) + CURSOR_SEPARATOR + session.updatedAt() + CURSOR_SEPARATOR + session.id();
        }
        return Base64.getUrlEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private Cursor decodeCursor(String cursor, SessionListFilter filter) {
        if (cursor == null || cursor.isBlank()) {
            return Cursor.empty();
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = raw.split("\\|", -1);
            if (parts.length == 8 && CURSOR_VERSION_V6.equals(parts[0])) {
                return decodeKeywordCursor(parts, filter);
            }
            Cursor decoded = decodeCursorValue(raw, filter.appId(), filter.title(), filter.channel(),
                    filter.appScope() == null ? null : filter.appScope().name());
            if (decoded.updatedAt() != null) {
                validateFilter(filter.keyword(), null, KEYWORD_FILTER_MISMATCH);
            }
            return decoded;
        } catch (IllegalArgumentException ex) {
            if (APP_ID_FILTER_MISMATCH.equals(ex.getMessage()) || TITLE_FILTER_MISMATCH.equals(ex.getMessage())
                    || CHANNEL_FILTER_MISMATCH.equals(ex.getMessage())
                    || APP_SCOPE_FILTER_MISMATCH.equals(ex.getMessage())
                    || KEYWORD_FILTER_MISMATCH.equals(ex.getMessage())) {
                throw ex;
            }
            return Cursor.empty();
        } catch (RuntimeException ex) {
            return Cursor.empty();
        }
    }

    private Cursor decodeKeywordCursor(String[] parts, SessionListFilter filter) {
        validateFilter(filter.appScope() == null ? null : filter.appScope().name(),
                decodeFilter(parts[1]), APP_SCOPE_FILTER_MISMATCH);
        validateFilter(filter.appId(), decodeFilter(parts[2]), APP_ID_FILTER_MISMATCH);
        validateFilter(filter.title(), decodeFilter(parts[3]), TITLE_FILTER_MISMATCH);
        validateFilter(filter.channel(), decodeFilter(parts[4]), CHANNEL_FILTER_MISMATCH);
        validateFilter(filter.keyword(), decodeFilter(parts[5]), KEYWORD_FILTER_MISMATCH);
        return new Cursor(Instant.parse(parts[6]), parts[7]);
    }

    private Cursor decodeCursorValue(
            String raw, String expectedAppId, String expectedTitle, String expectedChannel,
            String expectedAppScope) {
        String[] parts = raw.split("\\|", -1);
        if (parts.length == 4 && CURSOR_VERSION_V2.equals(parts[0])) {
            validateFilter(expectedAppScope, null, APP_SCOPE_FILTER_MISMATCH);
            validateFilter(expectedAppId, decodeFilter(parts[1]), APP_ID_FILTER_MISMATCH);
            validateFilter(expectedTitle, null, TITLE_FILTER_MISMATCH);
            validateFilter(expectedChannel, null, CHANNEL_FILTER_MISMATCH);
            return new Cursor(Instant.parse(parts[2]), parts[3]);
        }
        if (parts.length == 5 && CURSOR_VERSION_V3.equals(parts[0])) {
            validateFilter(expectedAppScope, null, APP_SCOPE_FILTER_MISMATCH);
            validateFilter(expectedAppId, decodeFilter(parts[1]), APP_ID_FILTER_MISMATCH);
            validateFilter(expectedTitle, decodeFilter(parts[2]), TITLE_FILTER_MISMATCH);
            validateFilter(expectedChannel, null, CHANNEL_FILTER_MISMATCH);
            return new Cursor(Instant.parse(parts[3]), parts[4]);
        }
        if (parts.length == 6 && CURSOR_VERSION_V4.equals(parts[0])) {
            validateFilter(expectedAppScope, null, APP_SCOPE_FILTER_MISMATCH);
            validateFilter(expectedAppId, decodeFilter(parts[1]), APP_ID_FILTER_MISMATCH);
            validateFilter(expectedTitle, decodeFilter(parts[2]), TITLE_FILTER_MISMATCH);
            validateFilter(expectedChannel, decodeFilter(parts[3]), CHANNEL_FILTER_MISMATCH);
            return new Cursor(Instant.parse(parts[4]), parts[5]);
        }
        if (parts.length == 7 && CURSOR_VERSION_V5.equals(parts[0])) {
            validateFilter(expectedAppScope, decodeFilter(parts[1]), APP_SCOPE_FILTER_MISMATCH);
            validateFilter(expectedAppId, decodeFilter(parts[2]), APP_ID_FILTER_MISMATCH);
            validateFilter(expectedTitle, decodeFilter(parts[3]), TITLE_FILTER_MISMATCH);
            validateFilter(expectedChannel, decodeFilter(parts[4]), CHANNEL_FILTER_MISMATCH);
            return new Cursor(Instant.parse(parts[5]), parts[6]);
        }
        return Cursor.empty();
    }

    private void validateFilter(String expected, String actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new IllegalArgumentException(message);
        }
    }

    private String encodeFilter(String value) {
        return value == null ? "" : Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private String decodeFilter(String value) {
        return value.isEmpty() ? null : new String(
                Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }

    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String normalizeTitle(String value) {
        String normalized = normalize(value);
        return normalized == null ? null : normalized.toLowerCase(Locale.ROOT);
    }

    private record Cursor(Instant updatedAt, String id) {
        static Cursor empty() {
            return new Cursor(null, null);
        }
    }
}
