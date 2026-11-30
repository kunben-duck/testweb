/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.port.workbench;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;

public interface WorkbenchOutputDisplay {
    Set<String> PUBLIC_EVENTS = Set.of("message.delta", "message.snapshot", "message.completed",
            "runtime.thinking", "runtime.tool", "runtime.progress", "runtime.card", "runtime.reference", "runtime.agent");

    record Display(String content, String checkpoint, boolean finished, List<WorkbenchOutputReader.Part> parts,
                   ArrayNode events) { }

    Display assemble(String operation, String checkpoint, ArrayNode frames, long watermark, Instant now,
                     BiFunction<ObjectNode, Long, ObjectNode> stepCard);
}
