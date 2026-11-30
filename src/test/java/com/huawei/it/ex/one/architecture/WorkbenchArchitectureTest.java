/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchMapper;

import com.sun.source.tree.MemberSelectTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import javax.tools.ToolProvider;

class WorkbenchArchitectureTest {
    private static final String APP = "com.huawei.it.ex.one.";
    private static final Path ROOT = Path.of("src/main/java/com/huawei/it/ex/one");

    @Test
    void domainDoesNotKnowTransportPersistenceSerializationOrChat() throws Exception {
        checkDependencies("domain/workbench", List.of("org.springframework.", "org.mybatis.", "org.apache.ibatis.",
                "com.fasterxml.jackson.", "tools.jackson.", "reactor.netty.", "java.net.", "java.sql.",
                APP + "application.", APP + "interfaces.", APP + "infrastructure.", APP + "domain.chat."));
    }

    @Test
    void workbenchApplicationDoesNotImportInfrastructure() throws Exception {
        checkDependencies("application", List.of(APP + "infrastructure."));
    }

    @Test
    void persistenceMapperImplementsTheApplicationOwnedWritePort() {
        assertThat(WorkbenchMapper.class).isAssignableTo(WorkbenchTaskRepository.class);
    }

    // Parse imports and qualified expressions, including fully qualified annotations. Comments are not dependencies.
    private void checkDependencies(String directory, List<String> forbidden) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        Set<String> violations = new LinkedHashSet<>();
        try (var paths = Files.walk(ROOT.resolve(directory)); var files = compiler.getStandardFileManager(null, null, null)) {
            var sources = paths.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/workbench/") || p.getFileName().toString().startsWith("Workbench"))
                    .toList();
            assertThat(sources).as(directory).isNotEmpty();
            var task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(sources));
            for (var unit : task.parse()) {
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitMemberSelect(MemberSelectTree tree, Void unused) {
                        String name = tree.toString();
                        if (forbidden.stream().anyMatch(name::startsWith)) {
                            violations.add(Path.of(unit.getSourceFile().toUri()).getFileName() + ": " + name);
                            return null;
                        }
                        return super.visitMemberSelect(tree, unused);
                    }
                }.scan(unit, null);
            }
        }
        assertThat(violations).as(directory + " dependency violations").isEmpty();
    }
}
