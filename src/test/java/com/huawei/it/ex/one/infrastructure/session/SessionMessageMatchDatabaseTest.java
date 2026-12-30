/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.integration.conversation.SessionListFilter;
import com.huawei.it.ex.one.domain.chat.ChatSession;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.InputStream;
import java.util.List;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** 仅在显式指定测试 JDBC URL 时执行；测试数据仅存在于本连接的临时表。 */
@EnabledIfSystemProperty(named = "sessionSearchTestJdbcUrl", matches = ".+")
class SessionMessageMatchDatabaseTest {
    @Test
    void picksNewestOwnedBodyHitAndReturnsOnlyItsLiteralContext() throws Exception {
        try (var connection = DriverManager.getConnection(System.getProperty("sessionSearchTestJdbcUrl"));
             var session = sessionFactory().openSession(connection)) {
            createFixture(connection);
            ChatSessionMapper mapper = session.getMapper(ChatSessionMapper.class);
            List<String> ids = List.of("s", "title", "other", "deleted");
            String keyword = "p%_!盈";
            var hits = mapper.findLatestMessageMatches("t", "u", ids, keyword,
                    SessionPageKeywordSearchExecutor.containsPattern(keyword));
            assertThat(hits).containsExactly(new SessionMessageMatchRow("s", "old-branch", "assistant",
                    "…" + "😀".repeat(40) + "P%_!盈" + "尾".repeat(40) + "…"));
            assertThat(mapper.findLatestMessageMatches("t", "u", ids, "ask", "%ask%"))
                    .containsExactly(new SessionMessageMatchRow("s", "q", "user", "ASK"));
        }
    }

    @Test
    void paginatesSessionsNotHitsAndDoesNotAttachLookaheadMatches() throws Exception {
        try (var connection = DriverManager.getConnection(System.getProperty("sessionSearchTestJdbcUrl"));
             var session = sessionFactory().openSession(connection)) {
            createFixture(connection);
            var repository = new MyBatisSessionRepository(session.getMapper(ChatSessionMapper.class));
            var filter = SessionListFilter.forPage(null, "P%_!盈", null, null);
            var first = repository.pageByTenantIdAndUserId("t", "u", filter, null, 1);
            assertThat(first.items()).extracting(ChatSession::id).containsExactly("title");
            assertThat(first.matchedMessages()).isEmpty();
            assertThat(first.nextCursor()).isNotBlank();
            var next = repository.pageByTenantIdAndUserId("t", "u", filter, first.nextCursor(), 1);
            assertThat(next.items()).extracting(ChatSession::id).containsExactly("s");
            assertThat(next.nextCursor()).isNull();
            assertThat(next.matchedMessages().get("s").messageId()).isEqualTo("old-branch");
            var numbered = repository.pageNumberByTenantIdAndUserId("t", "u", filter, 1, 20);
            assertThat(numbered.items()).extracting(ChatSession::id).containsExactly("title", "s");
            assertThat(numbered.totalRows()).isEqualTo(2L);
            assertThat(numbered.matchedMessages()).isEqualTo(next.matchedMessages());
        }
    }

    private SqlSessionFactory sessionFactory() throws Exception {
        Configuration config = new Configuration();
        String resource = "mapper/session/ChatSessionMapper.opengauss.xml";
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
        }
        return new SqlSessionFactoryBuilder().build(config);
    }

    private static void createFixture(Connection connection) throws SQLException {
        try (var sql = connection.createStatement()) {
            sql.execute("""
                    CREATE TEMP TABLE fin_ex_chat_session_t (
                        visible_flag VARCHAR(1),
                        id TEXT PRIMARY KEY, tenant_id TEXT, user_id TEXT, status TEXT, title TEXT,
                        channel TEXT, app_id TEXT, app_name TEXT, current_leaf_message_id TEXT, root_session_id TEXT,
                        branch_source_session_id TEXT, branch_source_message_id TEXT, last_node_order BIGINT DEFAULT 0,
                        latest_message_seq BIGINT DEFAULT 0, last_read_seq BIGINT DEFAULT 0, metadata_json TEXT,
                        created_at TIMESTAMPTZ DEFAULT now(), updated_at TIMESTAMPTZ DEFAULT now())
                    """);
            sql.execute("CREATE TEMP TABLE fin_ex_chat_message_t (id TEXT PRIMARY KEY, tenant_id TEXT,"
                    + " user_id TEXT, session_id TEXT, role TEXT, content TEXT, node_order BIGINT, created_at TIMESTAMP)");
            sql.execute("""
                    INSERT INTO fin_ex_chat_session_t (id,tenant_id,user_id,status,title,current_leaf_message_id) VALUES
                    ('s','t','u','ACTIVE','普通标题','q'),('title','t','u','ARCHIVED','P%_!盈','none'),
                    ('deleted','t','u','DELETED','P%_!盈','hidden'),('other','t','other','ACTIVE','P%_!盈','private')
                    """);
            sql.execute("""
                    INSERT INTO fin_ex_chat_message_t (id,tenant_id,user_id,session_id,role,content,node_order) VALUES
                    ('first','t','u','s','user','p%_!盈',1),
                    ('old-branch','t','u','s','assistant', repeat('😀',61) || 'P%_!盈' || repeat('尾',60),2),
                    ('q','t','u','s','user','ASK',3),
                    ('wildcards','t','u','s','user','Pxxxx!盈',4),
                    ('tool','t','u','s','tool','p%_!盈',5),
                    ('wrong-owner','t','other','s','assistant','p%_!盈',6),
                    ('wrong-tenant','other','u','s','assistant','p%_!盈',7),
                    ('hidden','t','u','deleted','assistant','p%_!盈',1),
                    ('private','t','other','other','assistant','p%_!盈',1)
                    """);
        }
    }
}
