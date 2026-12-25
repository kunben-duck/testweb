/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

class WorkbenchDocumentationTest {
    private static final Path DOCS = Path.of("docs");
    private static final Path WB = DOCS.resolve("architecture/workbench");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INPUT = "/requestBody/content/application~1json/examples";
    private static final Pattern BLOCK = Pattern.compile("(?ms)^```json\\R(.*?)^```");
    private static final Pattern LINK = Pattern.compile("\\]\\(([^)]+)\\)");

    private static JsonNode read(Path p) throws Exception {
        return JSON.readTree(p.toFile());
    }

    private static JsonNode api(String edition) throws Exception {
        return read(DOCS.resolve("openapi/workbench-" + edition + "-v1.json"));
    }

    private static JsonNode sample() throws Exception {
        return read(WB.resolve("monthly-close-example.json"));
    }

    private static List<JsonNode> examples(String manual) throws Exception {
        var matches = BLOCK.matcher(manual);
        List<JsonNode> result = new ArrayList<>();
        while (matches.find()) result.add(JSON.readTree(matches.group(1)));
        return result;
    }

    @Test
    void chatNotificationsAndHistoryDocumentTheSameCardBeforeAndAfterHandling() throws Exception {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Map<?, ?> spec = new Yaml(new SafeConstructor(options)).load(
                Files.readString(DOCS.resolve("openapi/financeex-chatservice-v1.yaml")));
        JsonNode examples = JSON.valueToTree(((Map<?, ?>) spec.get("components")).get("examples"));
        var manual = examples(Files.readString(WB.resolve("workbench-frontend-integration.md")));
        var pending = examples.at("/WebSocketSessionCardPending/value");
        var handled = examples.at("/WebSocketSessionCardUpdated/value");
        var before = examples.at("/SessionCardPendingHistory/value");
        var after = examples.at("/SessionCardHandledHistory/value");
        assertThat(manual).contains(pending, handled, before, after);
        var first = pending.at("/notification/data/message");
        var last = handled.at("/notification/data/message");
        for (String field : List.of("/messageId", "/sessionId", "/parts/0/partId", "/createdAt")) {
            assertThat(last.requiredAt(field)).isEqualTo(first.requiredAt(field));
        }
        assertThat(first.requiredAt("/parts/0/payload")).isEqualTo(before.requiredAt("/items/0/parts/0/payload"));
        assertThat(last.requiredAt("/parts/0/payload")).isEqualTo(after.requiredAt("/items/0/parts/0/payload"));
        var form = first.requiredAt("/parts/0/payload/diyCardScene");
        var receipt = last.requiredAt("/parts/0/payload/diyCardScene");
        assertThat(form.required("data")).isEqualTo(receipt.required("displayData"));
        assertThat(form.required("status").textValue()).isEqualTo("PENDING");
        assertThat(receipt.required("status").textValue()).isEqualTo("HANDLED");
        assertThat(receipt.requiredAt("/resultData/approved").booleanValue()).isTrue();
    }

    @Test
    void editionsPartitionExactOperationsAndHandbooksUseTheirRequestExamples() throws Exception {
        var all = api("tasks");
        var ids = new HashSet<String>();
        for (String edition : List.of("agent", "frontend")) {
            var spec = api(edition);
            boolean agent = edition.equals("agent");
            String manual = Files.readString(WB.resolve("workbench-" + edition + "-integration.md"));
            var documented = examples(manual);
            int count = 0;
            for (var entry : spec.required("paths").properties()) {
                assertThat(entry.getKey().startsWith("/v1/internal/")).isEqualTo(agent);
                assertThat(entry.getKey()).doesNotContain("/actions", "/commands");
                assertThat(entry.getValue()).isEqualTo(all.required("paths").required(entry.getKey()));
                for (var method : entry.getValue().properties()) {
                    assertThat(method.getKey()).isIn("post", "get");
                    var op = method.getValue();
                    assertThat(ids.add(op.required("operationId").textValue())).isTrue();
                    for (var example : op.at(INPUT)) assertThat(documented).contains(example.required("value"));
                    for (var response : op.required("responses")) {
                        for (var ex : response.at("/content/application~1json/examples")) {
                            assertThat(documented).as(op.path("operationId").asText()).contains(ex.required("value"));
                        }
                    }
                    count++;
                }
            }
            assertThat(count).isEqualTo(agent ? 2 : 10);
            for (var r : spec.findValuesAsText("$ref")) {
                assertThat(r).startsWith("#/components/");
                assertThat(spec.at(r.substring(1)).isMissingNode()).as(r).isFalse();
            }
        }
        assertThat(all.required("paths").size()).isEqualTo(11);
        assertThat(all.toString()).doesNotContain("X-Task-Client", "activeCards");
    }

    @Test
    void machineRequestsUseJsonAndOnlyIndependentCreationExamplesSupplyTheirTenant() throws Exception {
        var book = sample();
        for (String branch : List.of("transactions", "chatBranch")) {
            for (var entry : book.required(branch)) {
                if (entry.required("endpoint").textValue().startsWith("POST /v1/internal/")) {
                    assertThat(entry.has("headers")).isFalse();
                    var request = entry.required("request");
                    if (entry.required("endpoint").textValue().equals("POST /v1/internal/tasks")
                            && !"CHAT".equals(request.required("channel").asText())) {
                        assertThat(request.required("tenantId").asText()).isNotBlank();
                    } else {
                        assertThat(request.has("tenantId")).isFalse();
                    }
                }
            }
        }
        for (var route : api("agent").required("paths")) {
            var op = route.required("post");
            assertThat(op.path("parameters").findValuesAsText("in")).doesNotContain("header");
            assertThat(op.at("/requestBody/content/application~1json").isObject()).isTrue();
        }
    }

    @Test
    void allLocalManualLinksAndRawRequirementsSurviveExport() throws Exception {
        byte[] original = Files.readAllBytes(WB.resolve("workbench-task-fields.md"));
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original)))
                .isEqualTo("1529d3dc69b828d00f1a45e174ac6fdfb42bb0e261872a866fff86a8d3e0e35f");
        try (var files = Files.list(WB)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".md")).toList()) {
                String content = Files.readString(p);
                var links = LINK.matcher(content);
                while (links.find()) {
                    var parts = links.group(1).split("#", 2);
                    if (parts[0].contains("://")) continue;
                    Path target = parts[0].isEmpty() ? p : WB.resolve(parts[0]);
                    assertThat(target).as("%s: %s", p, links.group(1)).isRegularFile();
                    if (parts.length > 1) assertThat(Files.readString(target)).contains("id=\"" + parts[1] + "\"");
                }
                examples(content);
            }
        }
    }

    @Test
    void ledgerCursorsCountOnlyCommittedEventsAndRowImagesMatchTheDictionary() throws Exception {
        var book = sample();
        var tables = book.required("tables");
        assertThat(tables.size()).isEqualTo(15);
        assertThat(tables.at("/fin_ex_wb_task_group_msg_t/columns")).hasSize(8);
        assertThat(tables.at("/fin_ex_wb_task_group_t/columns")).hasSize(8);
        assertThat(tables.at("/fin_ex_wb_task_t/columns").size()).isEqualTo(39);
        assertThat(tables.at("/fin_ex_wb_task_step_t/columns").size()).isEqualTo(22);
        var transactions = book.required("transactions");
        assertThat(transactions.size()).isEqualTo(16);
        int version = 0, feed = 0, taskSeq = 0, stepSeq = 0;
        Map<String,Integer> inputs = new HashMap<>();
        var seenTables = new HashSet<String>();
        for (JsonNode t : transactions) {
            for (var write : t.required("writes")) {
                String table = write.required("table").asText();
                seenTables.add(table);
                var names = new HashSet<String>();
                tables.required(table).required("columns").forEach(c -> names.add(c.asText()));
                for (String image : List.of("before", "after")) {
                    if (!write.has(image)) continue;
                    assertThat(write.get(image).properties().stream().map(Map.Entry::getKey).toList())
                            .containsExactlyInAnyOrderElementsOf(names);
                }
            }
            for (var e : t.required("events")) {
                var event = e.at("/details/event");
                boolean step = "STEP_OUTPUT".equals(event.required("kind").asText());
                assertThat(e.required("offset").textValue()).isEqualTo(Integer.toString(step ? ++stepSeq : ++feed));
                assertThat(e.required("topicId").asText().endsWith(":step:s1")).isEqualTo(step);
                if (step || event.has("outputSeq")) {
                    assertThat(event.required("outputSeq").textValue()).isEqualTo(Integer.toString(step ? stepSeq : ++taskSeq));
                } else {
                    assertThat(event.required("taskVersion").textValue()).isEqualTo(Integer.toString(++version));
                }
            }
            var r = t.required("request");
            var ack = t.required("response");
            if (r.has("firstFrameNo")) {
                String op = r.required("operationId").asText();
                int first = inputs.getOrDefault(op, 0) + 1;
                int last = first + r.required("frames").size() - 1;
                assertThat(r.required("firstFrameNo").textValue()).isEqualTo(Integer.toString(first));
                assertThat(ack.required("lastAcceptedFrameNo").textValue()).isEqualTo(Integer.toString(last));
                assertThat(ack.required("lastOutputSeq").textValue())
                        .isEqualTo(Integer.toString("STEP".equals(r.path("scope").asText()) ? stepSeq : taskSeq));
                inputs.put(op, last);
            } else if (ack.has("taskVersion")) {
                assertThat(ack.required("taskVersion").textValue()).isEqualTo(Integer.toString(version));
                assertThat(ack.required("feedSeq").textValue()).isEqualTo(Integer.toString(feed));
            }
        }
        assertThat(seenTables).hasSize(13);
        assertThat(List.of(version, feed, taskSeq, stepSeq)).containsExactly(8, 10, 2, 7);
        assertThat(book.at("/transactions/1/response/taskId")).isNotEqualTo(book.at("/chatBranch/0/response/taskId"));
        assertThat(transactions.get(9).required("writes").size()).isZero();
        assertThat(transactions.get(14).required("request").toString()).doesNotContain("task.updated");
    }

    @Test
    void plainDomainFramesMatchDocumentedOutputAndHeartbeatsConsumeNoDisplaySequence() throws Exception {
        var normalizer = new DomainAgentResponseNormalizer(JSON);
        var transactions = sample().required("transactions");
        for (int n : List.of(2, 4, 6, 11)) {
            var t = transactions.get(n);
            var state = normalizer.newStreamState();
            int index = 0;
            for (var frame : t.at("/request/frames")) {
                for (var event : normalizer.normalizeCallbackFrame(null, null, frame, state)) {
                    var expected = t.path("events").get(index++).at("/details/event");
                    assertThat(event.type()).isEqualTo(expected.required("type").asText());
                    assertThat(JSON.<JsonNode>valueToTree(event.payload())).isEqualTo(expected.required("payload"));
                }
            }
            assertThat(index).isEqualTo(t.required("events").size());
        }
    }

    @Test
    void protectedCardsAndDestructiveActionsHaveExplicitBoundaries() throws Exception {
        var book = sample();
        var step = book.at("/reads/stepProcess");
        var human = step.at("/operations/0/parts/2/payload");
        assertThat(human.required("waitEventId")).isEqualTo(step.required("waitEventId"));
        assertThat(step.required("waitEventId")).isEqualTo(book.at("/transactions/7/request/eventId"));
        assertThat(step.has("activeCards")).isFalse();
        assertThat(book.path("reads").toString()).doesNotContain("visibleUserIds");
        var refresh = book.required("ws").get(book.required("ws").size() - 1);
        assertThat(refresh.at("/details/event")).isEqualTo(JSON.readTree(
                "{\"kind\":\"STEP_OUTPUT\",\"outputSeq\":\"4\",\"refresh\":true}"));
        assertThat(refresh.required("offset")).isEqualTo(refresh.at("/details/event/outputSeq"));
        assertThat(book.at("/alternatives/remove/frames/0/action").asText()).isEqualTo("REMOVE");
        var runs = api("frontend").required("paths").required("/v1/chat/runs").required("post").at(INPUT);
        for (String action : List.of("terminate", "delete")) {
            var a = runs.required(action).at("/value/workbenchAction");
            assertThat(a.required("confirmationToken").textValue()).matches("[0-9]{1,12}\\.[A-Za-z0-9_-]{43}");
            assertThat(a.has("confirmed")).isFalse();
            assertThat(a.required("action").asText()).isEqualToIgnoringCase(action);
            assertThat(a.required("expectedTaskVersion").isTextual()).isTrue();
        }
    }
}
