/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import java.sql.SQLException;

import javax.sql.DataSource;

/** Only ever connects to the random loopback port of the container created by this instance. */
final class WorkbenchMonthlyClosePostgresFixture implements AutoCloseable {
    private final String container;
    final DataSource dataSource;

    WorkbenchMonthlyClosePostgresFixture() throws Exception {
        String db = "monthly_" + UUID.randomUUID().toString().replace("-", "");
        String password = UUID.randomUUID().toString();
        container = docker("run", "--pull=never", "--rm", "--detach", "--name", db,
                "--publish", "127.0.0.1::5432", "--tmpfs", "/var/lib/postgresql/data",
                "--env", "POSTGRES_DB=" + db, "--env", "POSTGRES_PASSWORD=" + password, "postgres:16");
        try {
            if (!container.matches("[a-f0-9]{64}")) throw new IOException("Invalid new container ID");
            String address = docker("port", container, "5432/tcp");
            if (!address.matches("127\\.0\\.0\\.1:[0-9]{1,5}")) throw new IOException("Not a loopback port");
            dataSource = new DriverManagerDataSource("jdbc:postgresql://" + address + "/" + db
                    + "?connectTimeout=2&socketTimeout=10", "postgres", password);
            awaitReady();
            var jdbc = new JdbcTemplate(dataSource);
            if (!db.equals(jdbc.queryForObject("select current_database()", String.class))) {
                throw new IllegalStateException("Unexpected database");
            }
            jdbc.execute("create table fin_ex_chat_session_t (id varchar(64) primary key, tenant_id varchar(128), "
                    + "user_id varchar(128), status varchar(32))");
            jdbc.execute("""
                    CREATE TABLE fin_ex_chat_run_t (id varchar(64) PRIMARY KEY, tenant_id varchar(64) NOT NULL,
                        user_id varchar(64) NOT NULL, session_id varchar(64) NOT NULL, status varchar(32) NOT NULL,
                        created_at timestamptz NOT NULL, first_seq bigint, user_message_id varchar(64))
                    """);
            String ddl = resource("db/workbench/init-workbench.sql");
            jdbc.execute(ddl.replace("NVARCHAR2(", "VARCHAR("));
        } catch (Exception | AssertionError failure) {
            close();
            throw failure;
        }
    }

    private void awaitReady() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            try (var connection = dataSource.getConnection()) {
                if (connection.isValid(2)) return;
            } catch (SQLException starting) {
                if (System.nanoTime() >= deadline) throw starting;
            }
            if (System.nanoTime() >= deadline) throw new IOException("Temporary postgres did not become ready");
            Thread.sleep(100);
        }
    }

    static String resource(String path) throws IOException {
        return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
    }

    // Only translate UPSERT spelling for PG16. Predicates, joins, target columns and constraints stay under test.
    static String postgresMapper(String xml) {
        return xml.replace("ON DUPLICATE KEY UPDATE NOTHING", "ON CONFLICT DO NOTHING")
                .replace("ON DUPLICATE KEY UPDATE display_name=", "ON CONFLICT (task_id,user_id) DO UPDATE SET display_name=")
                .replace("ON DUPLICATE KEY UPDATE group_id =", "ON CONFLICT (task_id,step_id) DO UPDATE SET group_id =")
                .replace("ON DUPLICATE KEY UPDATE last_output_seq=",
                        "ON CONFLICT (task_id,step_id,wait_event_id,card_id) DO UPDATE SET last_output_seq=")
                .replace("ON DUPLICATE KEY UPDATE title =", "ON CONFLICT (task_id,group_id) DO UPDATE SET title =")
                .replace("ON DUPLICATE KEY UPDATE content_text=", "ON CONFLICT (task_id,operation_id,part_order) DO UPDATE SET content_text=");
    }

    private static String docker(String... args) throws Exception {
        var command = new ArrayList<>(List.of("docker", "--host", "unix:///var/run/docker.sock"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        if (!process.waitFor(45, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Temporary postgres: docker command timed out");
        }
        if (process.exitValue() != 0) throw new IOException("Temporary postgres: docker " + args[0] + " failed");
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).trim();
    }

    @Override public void close() throws Exception {
        if (container.matches("[a-f0-9]{64}")) docker("rm", "--force", "--volumes", container);
    }
}
