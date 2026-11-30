/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.runtime.domainagent;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputDisplay;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Part;
import com.huawei.it.ex.one.application.service.chat.WorkbenchTaskDisplayAssembly;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.ChatMessagePart;
import com.huawei.it.ex.one.domain.chat.ChatMessagePartDraft;
import com.huawei.it.ex.one.domain.chat.RuntimeEvent;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer.DomainAgentStreamState;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

@Component
public class WorkbenchOutputDisplayAdapter implements WorkbenchOutputDisplay {
    private record Cursor(int format, DomainAgentStreamState.DisplayCursor parser,
                          WorkbenchTaskDisplayAssembly.Cursor assembly) { }
    private final ObjectMapper mapper;
    private final WorkbenchTaskJson json;
    private final DomainAgentResponseNormalizer normalizer;

    public WorkbenchOutputDisplayAdapter(ObjectMapper mapper, WorkbenchTaskJson json, DomainAgentResponseNormalizer normalizer) {
        this.mapper = mapper;
        this.json = json;
        this.normalizer = normalizer;
    }

    @Override
    public Display assemble(String op, String checkpoint, ArrayNode frames, long watermark, Instant now,
                            BiFunction<ObjectNode, Long, ObjectNode> stepCard) {
        Cursor old = checkpoint == null ? null : mapper.convertValue(json.read(checkpoint), Cursor.class);
        if (old != null && old.format() != 1) throw new IllegalStateException("Unknown workbench checkpoint");
        var parser = DomainAgentStreamState.resume(old == null ? null : old.parser());
        var assembly = new WorkbenchTaskDisplayAssembly(old == null ? null : old.assembly());
        var events = json.array();
        boolean finished = false;
        long seq = watermark;
        for (var input : frames) {
            if (finished) throw WorkbenchTaskJson.bad("FRAMES_AFTER_END");
            var frame = WorkbenchTaskJson.object(input);
            List<ChatEvent> batch;
            if ("workbench.step_card".equals(frame.path("type").textValue())) {
                var payload = stepCard.apply(frame, Math.incrementExact(seq));
                batch = List.of(RuntimeEvent.card(null, null, mapper.convertValue(payload, new TypeReference<>() { })));
            } else {
                batch = normalize(frame, parser);
            }
            for (var event : batch) {
                if (!PUBLIC_EVENTS.contains(event.type())) continue;
                assembly.observe(event);
                seq = Math.incrementExact(seq);
                events.addObject().put("outputSeq", Long.toString(seq)).put("operationId", op)
                        .put("type", event.type()).set("payload", json.tree(event.payload()));
                finished |= "message.completed".equals(event.type());
            }
        }
        var cursor = assembly.checkpoint();
        List<Part> parts = new ArrayList<>();
        var drafts = assembly.parts();
        for (int i = 0; i < drafts.size(); i++) parts.add(part(op, drafts.get(i), assembly.order(i) + 1));
        if (finished) {
            parts.add(part(op, new ChatMessagePartDraft("ANSWER", "message.snapshot", assembly.content(),
                    Map.of("content", assembly.content(), "serverTimestampMs", now.toEpochMilli())), cursor.count() + 1));
        }
        return new Display(assembly.content(), json.tree(new Cursor(1, parser.displayCursor(), cursor)).toString(),
                finished, List.copyOf(parts), events);
    }

    private List<ChatEvent> normalize(ObjectNode frame, DomainAgentStreamState parser) {
        try {
            return normalizer.normalizeCallbackFrame(null, null, frame, parser);
        } catch (DomainAgentProtocolException ex) {
            throw WorkbenchTaskJson.bad("OUTPUT_FRAME");
        }
    }

    private Part part(String op, ChatMessagePartDraft p, int order) {
        var item = new ChatMessagePart(null, null, null, null, null, null, p.partType(), p.sourceType(),
                p.contentText(), p.title(), p.status(), p.channel(), p.displayHint(), p.visible(), p.payload(), order, null);
        boolean card = "workbench.step_card".equals(item.sourceType());
        return new Part(op, order, item.partType(), item.sourceType(), card ? null : item.contentText(),
                card ? (String) p.payload().get("title") : item.title(), card ? "COMPLETED" : item.status(),
                item.channel(), item.displayHint(), item.visible(), json.tree(item.payload()).toString());
    }
}
