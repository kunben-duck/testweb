/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputWriter;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.reflection.ParamNameResolver;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

class WorkbenchOutputMapperTest {
    private static final Path FILE = Path.of("src/main/resources/mapper/persistence/WorkbenchOutputMapper.opengauss.xml");
    private final Configuration cfg = new Configuration();

    private String sql(String method, Object args) {
        return cfg.getMappedStatement(WorkbenchOutputMapper.class.getName() + "." + method).getBoundSql(args)
                .getSql().replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    @Test
    void realMapperBindsBothPortsAndKeepsDistinctLockAndWatermarkOwners() throws Exception {
        try (InputStream xml = Files.newInputStream(FILE)) {
            new XMLMapperBuilder(xml, cfg, FILE.toString(), cfg.getSqlFragments()).parse();
        }
        for (var m : WorkbenchOutputMapper.class.getMethods()) {
            assertThat(cfg.hasStatement(WorkbenchOutputMapper.class.getName() + "." + m.getName())).isTrue();
        }
        var m = WorkbenchOutputWriter.class.getMethod("lockTask", String.class, String.class, boolean.class);
        var names = new ParamNameResolver(cfg, m);
        assertThat(sql("lockTask", names.getNamedParams(new Object[]{"tenant", "T", true}))).endsWith("for update");
        assertThat(sql("lockTask", names.getNamedParams(new Object[]{"tenant", "T", false}))).endsWith("for share");
        assertThat(sql("lockStep", Map.of())).endsWith("for update");
        assertThat(sql("lockOperation", Map.of())).endsWith("for update");
        assertThat(sql("advanceStep", Map.of())).contains("fin_ex_wb_task_step_t").doesNotContain("task_version", "step_version", "feed_seq");
        assertThat(sql("advanceTask", Map.of())).contains("last_feed_seq", "last_task_output_seq").doesNotContain("task_version=");
        assertThat(sql("prune", Instant.EPOCH)).contains("set events_json=null", "limit 256")
                .doesNotContain("delete", "ack_json", "payload_hash", "fin_ex_wb_task_op_part_t");
        assertThat(sql("outputRange", new WorkbenchOutputReader.Range("T", null, 0, 5, Instant.EPOCH)))
                .contains("step_id is null", "last_feed_seq > ?", "first_feed_seq <= ?", "case when expires_at > ?");
        assertThat(sql("outputRange", new WorkbenchOutputReader.Range("T", "S", 0, 5, Instant.EPOCH)))
                .contains("step_id=?", "last_output_seq > ?", "first_output_seq <= ?");
        var params = Map.of("taskId", "T", "stepId", "S", "operations", List.of("op"));
        assertThat(sql("parts", params)).contains("o.operation_id=p.operation_id", "step_id=?", "p.operation_id in");
        assertThat(Arrays.stream(WorkbenchOutputMapper.class.getInterfaces())).containsExactly(WorkbenchOutputReader.class, WorkbenchOutputWriter.class);
    }
}
