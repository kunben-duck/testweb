/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.session;

import com.huawei.it.ex.one.application.config.SessionSearchProperties;
import com.huawei.it.ex.one.domain.chat.ChatSessionMessageMatch;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 在有界只读事务内执行会话关键字搜索；游标搜索不查询总数。 */
@Component
@EnableConfigurationProperties(SessionSearchProperties.class)
public class SessionPageKeywordSearchExecutor {
    private final ChatSessionMapper mapper;

    public SessionPageKeywordSearchExecutor(ChatSessionMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(
            readOnly = true,
            timeoutString = "${financeex.session-search.database-query-timeout-seconds:2}"
    )
    public Result search(Query query) {
        String pattern = containsPattern(query.keyword());
        long totalRows = mapper.countPageByOwner(
                query.tenantId(), query.userId(), query.appId(), pattern,
                query.channel(), query.mainSiteOnly());
        List<ChatSessionRow> rows = totalRows == 0 || query.offset() >= totalRows
                ? List.of()
                : mapper.findNumberPageByOwner(
                        query.tenantId(), query.userId(), query.appId(), pattern,
                        query.channel(), query.mainSiteOnly(), query.limit(), query.offset());
        return new Result(totalRows, rows, matches(query.tenantId(), query.userId(), query.keyword(), rows));
    }

    @Transactional(
            readOnly = true,
            timeoutString = "${financeex.session-search.database-query-timeout-seconds:2}"
    )
    public Result searchCursor(CursorQuery query) {
        List<ChatSessionRow> rows = mapper.findPageByOwner(
                query.tenantId(), query.userId(), query.appId(), query.titlePattern(), containsPattern(query.keyword()),
                query.channel(), query.mainSiteOnly(), query.cursorUpdatedAt(), query.cursorId(), query.limit());
        // 最后一条额外记录只用来判断是否有下一页。
        List<ChatSessionRow> visible = rows.subList(0, Math.min(rows.size(), query.limit() - 1));
        return new Result(0, rows, matches(query.tenantId(), query.userId(), query.keyword(), visible));
    }

    private Map<String, ChatSessionMessageMatch> matches(
            String tenantId, String userId, String keyword, List<ChatSessionRow> visible) {
        if (visible.isEmpty()) {
            return Map.of();
        }
        List<String> ids = visible.stream().map(ChatSessionRow::getId).toList();
        return mapper.findLatestMessageMatches(tenantId, userId, ids, keyword, containsPattern(keyword)).stream()
                .collect(Collectors.toUnmodifiableMap(SessionMessageMatchRow::sessionId,
                        row -> new ChatSessionMessageMatch(row.messageId(), row.role(), row.snippet())));
    }

    static String containsPattern(String literal) {
        return literal == null ? null : "%" + literal.replace("!", "!!")
                .replace("%", "!%").replace("_", "!_") + "%";
    }

    public record CursorQuery(
            String tenantId,
            String userId,
            String appId,
            String titlePattern,
            String keyword,
            String channel,
            boolean mainSiteOnly,
            Instant cursorUpdatedAt,
            String cursorId,
            int limit
    ) {}

    public record Query(
            String tenantId,
            String userId,
            String appId,
            String keyword,
            String channel,
            boolean mainSiteOnly,
            int limit,
            long offset
    ) {}

    public record Result(long totalRows, List<ChatSessionRow> rows, Map<String, ChatSessionMessageMatch> matches) {
        public Result {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }
}
