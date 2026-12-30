/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.domain.chat.ChatSession;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

class ProactiveSessionPersistenceTest {
    @Test
    void sessionIsHiddenUntilTheSameTransactionCommitsVisibilityAndUnreadWatermark() throws Exception {
        var data = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:;MODE=PostgreSQL", "sa", "");
        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), data));
        String resource = "mapper/session/ChatSessionMapper.opengauss.xml";
        try (InputStream xml = getClass().getClassLoader().getResourceAsStream(resource)) {
            new XMLMapperBuilder(xml, config, resource, config.getSqlFragments()).parse();
        }
        try (var db = new SqlSessionFactoryBuilder().build(config).openSession();
             var ddl = db.getConnection().createStatement()) {
            String init = Files.readString(Path.of("src/main/resources/db/init-20260718.sql"));
            ddl.execute(init.substring(0, init.indexOf(';')).replace("NVARCHAR2", "VARCHAR")
                    .replace("TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE"));
            var mapper = db.getMapper(ChatSessionMapper.class);
            var repo = new MyBatisSessionRepository(mapper);
            Instant now = Instant.now();
            repo.save(new ChatSession("legacy", "t", "u", "old", "ACTIVE", "web", now, now));
            ddl.execute("UPDATE fin_ex_chat_session_t SET visible_flag = NULL WHERE id = 'legacy'");
            repo.save(new ChatSession("s", "t", "u", "title", "ACTIVE", "web", "a", "app", "q",
                    "s", null, null, 1L, 0, 0, null, now, now, true));
            db.commit();
            assertThat(repo.findById("s")).isEmpty();
            assertThat(repo.findByTenantIdAndUserIdAndId("t", "u", "s")).isEmpty();
            assertThat(repo.findByTenantIdAndUserId("t", "u")).extracting(ChatSession::id).containsExactly("legacy");
            assertThat(repo.findAppsByTenantIdAndUserId("t", "u")).isEmpty();
            assertThat(repo.lockAndFindForMessageMutation("t", "u", "s").hidden()).isTrue();
            assertThat(repo.reveal("t", "other", "s", 9)).isFalse();
            assertThat(repo.reveal("t", "u", "s", 9)).isTrue();
            db.rollback();
            assertThat(repo.findById("s")).isEmpty();
            assertThat(repo.reveal("t", "u", "s", 10)).isTrue();
            db.commit();
            assertThat(repo.reveal("t", "u", "s", 11)).isFalse();
            var session = repo.findByTenantIdAndUserIdAndId("t", "u", "s").orElseThrow();
            assertThat(session.hidden()).isFalse();
            assertThat(session.hasUnread()).isTrue();
            assertThat(session.latestMessageSeq()).isEqualTo(10);
            assertThat(session.currentLeafMessageId()).isEqualTo("q");
            assertThat(repo.findAppsByTenantIdAndUserId("t", "u")).hasSize(1);
        }
    }
}
