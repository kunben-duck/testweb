/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.runtime.domainagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.agent.RuntimeInteractionDispatchState;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskChatBinding;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.document.DocumentSource;
import com.huawei.it.ex.one.domain.document.DocumentStatus;
import com.huawei.it.ex.one.domain.document.UploadedDocument;
import com.huawei.it.ex.one.domain.memory.ConversationMemoryMessage;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

class DomainAgentChatRequestMapperTest {
    private final DomainAgentProperties properties = new DomainAgentProperties();
    private final DomainAgentChatRequestMapper mapper =
            new DomainAgentChatRequestMapper(properties);

    @Test
    void workbenchForwardsPlatformSessionAlongsideDomainRuntimeSession() {
        var query = new DomainAgentRequest(new UserContext("tenant", "user", "user"), "platform-session",
                "run", "skill", "domain-session", "hello", List.of(), Map.of("chatSessionId", "forged"),
                RuntimeForwardHeaders.empty());
        assertThat(mapper.toWireRequest(query)).containsEntry("globalUserId", "user")
                .doesNotContainKey("chatSessionId");

        mapper.setWorkbenchTaskBinding(mock(WorkbenchTaskChatBinding.class));
        assertThat(mapper.toWireRequest(query)).containsEntry("sessionId", "domain-session")
                .containsEntry("chatSessionId", "platform-session")
                .containsEntry("globalUserId", "user")
                .doesNotContainKeys("taskCreationContext", "scheduleTrigger");
        var answer = interaction(Map.of("approved", false, "questionnaireAnswers", Map.of("ignore", true)));
        assertThat(mapper.toInteractionWireRequest(answer)).containsEntry("sessionId", "runtime-session")
                .containsEntry("chatSessionId", "session");
    }

    @Test
    void ordinaryQueryOverridesClientIdentityWithGlobalIdAsText() {
        var user = new UserContext("tenant", "00859938", "user", "account", null, null,
                "EMPLOYEE", null, null, null, null, 123456789L);
        var query = new DomainAgentRequest(user, "session", "run", "skill", "domain-session", "hello",
                List.of(), Map.of("globalUserId", "forged"), RuntimeForwardHeaders.empty());

        assertThat(mapper.toWireRequest(query)).containsEntry("globalUserId", "123456789")
                .doesNotContainKey("scheduleTrigger");
        assertThat(query.metadata()).containsEntry("globalUserId", "forged");
    }

    @Test
    void questionnaireControlUsesOnlyTrustedIdsAndNeverResendsQueryOrFiles() {
        Map<String, Object> response = Map.of("approved", true, "scope", "once",
                "questionnaireAnswers", Map.of("label", Map.of("期间", "本月")),
                "metadata", Map.of("skillId", "forged", "runId", "forged", "query", "forged"));
        assertThat(mapper.toInteractionWireRequest(interaction(response)))
                .containsExactlyInAnyOrderEntriesOf(Map.of("type", "approval-response", "runId", "run-b",
                        "messageId", "user-message", "sessionId", "runtime-session", "skillId", "skill-a",
                        "request_id", "q1", "approved", true, "scope", "once",
                        "questionnaire_answers", Map.of("label", Map.of("期间", "本月"), "ignore", false)));
        assertThat(mapper.toInteractionWireRequest(interaction(Map.of("approved", false,
                "questionnaireAnswers", Map.of("ignore", true)))))
                .containsEntry("approved", false).containsEntry("questionnaire_answers", Map.of("ignore", true));
        assertThatThrownBy(() -> mapper.toInteractionWireRequest(interaction(Map.of("approved", true,
                "questionnaireAnswers", Map.of("ignore", true)))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private AgentRuntimeInteractionResponseRequest interaction(Map<String, Object> response) {
        return new AgentRuntimeInteractionResponseRequest("tenant", "user", "user", null, "session", "run-b",
                "runtime-session", "domain-agent", "interaction", "CLARIFICATION", "q1", response,
                RuntimeForwardHeaders.empty(), TraceContext.empty(),
                Map.of("userMessageId", "user-message", "skillId", "skill-a"), RuntimeInteractionDispatchState.tracked());
    }

    @Test
    void questionnaireIgnoreDetailsPreserveWireShapeAndOrder() {
        List<Map<String, String>> user = List.of(Map.of("question", "范围", "reason", "USER"));
        List<Map<String, String>> mixed = List.of(Map.of("question", "期间", "reason", "USER"),
                Map.of("question", "范围", "reason", "TIMEOUT"));
        List<Map<String, String>> timeout = List.of(Map.of("question", "期间", "reason", "TIMEOUT"),
                Map.of("question", "范围", "reason", "TIMEOUT"));
        List<Map<String, String>> allUser = List.of(Map.of("question", "期间", "reason", "USER"), user.getFirst());
        List<Map<String, Object>> inputs = List.of(
                Map.of("ignore", true, "ignoredQuestions", timeout),
                Map.of("ignore", true, "ignoredQuestions", allUser),
                Map.of("ignore", true, "ignoredQuestions", mixed),
                Map.of("label", Map.of("期间", "本月"), "ignoredQuestions", user),
                Map.of("ignoredQuestions", user),
                Map.of("label", Map.of(), "ignoredQuestions", user));
        List<Map<String, Object>> expected = List.of(
                Map.of("ignore", true, "ignored_questions", timeout),
                Map.of("ignore", true, "ignored_questions", allUser),
                Map.of("ignore", true, "ignored_questions", mixed),
                Map.of("label", Map.of("期间", "本月"), "ignore", false, "ignored_questions", user),
                Map.of("ignore", false, "ignored_questions", user),
                Map.of("ignore", false, "ignored_questions", user));
        for (int i = 0; i < inputs.size(); i++) {
            Map<String, Object> wire = mapper.toInteractionWireRequest(interaction(Map.of(
                    "approved", i >= 3, "questionnaireAnswers", inputs.get(i))));
            assertThat(wire).containsExactlyInAnyOrderEntriesOf(Map.of("type", "approval-response",
                    "runId", "run-b", "messageId", "user-message", "sessionId", "runtime-session",
                    "skillId", "skill-a", "request_id", "q1", "approved", i >= 3, "scope", "once",
                    "questionnaire_answers", expected.get(i)));
            assertThat(wire.toString()).doesNotContain("ignoredQuestions");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardsMetadataExtensionsButOverridesReservedBindingFields() {
        Map<String, Object> metadata = Map.of(
                "runId", "forged-run",
                "workbenchCommand", Map.of("action", "TERMINATE"),
                "messageId", "forged-message",
                "skillId", "skill-tax",
                "query", "front query",
                "platform", "MOBILE",
                "sceneParam", Map.of(
                        "taxYear", "2026",
                        "docList", List.of(Map.of(
                                "docId", "domain-doc-001",
                                "docName", "front-name.pdf"
                        ))
                )
        );

        Map<String, Object> wire = mapper.toWireRequest(request(metadata, List.of(domainAgentDocument())));

        assertThat(wire)
                .containsEntry("runId", "run1")
                .containsEntry("messageId", "msg-user-1")
                .containsEntry("skillId", "skill-tax")
                .containsEntry("query", "hello")
                .containsEntry("sessionId", "session1")
                .containsEntry("platform", "MOBILE")
                .doesNotContainKeys("isThinking", "qaType", "streamFlag", "supMsg", "workbenchCommand");
        Map<String, Object> sceneParam = (Map<String, Object>) wire.get("sceneParam");
        assertThat(sceneParam).containsEntry("taxYear", "2026");
        List<Map<String, Object>> docList = (List<Map<String, Object>>) sceneParam.get("docList");
        assertThat(docList).containsExactly(Map.of(
                "docId", "domain-doc-001",
                "docName", "front-name.pdf"
        ));
    }

    @Test
    void acceptsAttachmentsWithoutMetadataDocList() {
        DomainAgentRequest request = request(Map.of("skillId", "skill-tax"), List.of(domainAgentDocument()));

        assertThat(mapper.toWireRequest(request)).doesNotContainKey("sceneParam");
    }

    @Test
    @SuppressWarnings("unchecked")
    void acceptsDocListThatDoesNotMatchAttachments() {
        DomainAgentRequest request = request(Map.of(
                "sceneParam", Map.of("docList", List.of(Map.of("docId", "forged-doc")))
        ), List.of(domainAgentDocument()));

        Map<String, Object> wire = mapper.toWireRequest(request);

        Map<String, Object> sceneParam = (Map<String, Object>) wire.get("sceneParam");
        assertThat(sceneParam.get("docList"))
                .isEqualTo(List.of(Map.of("docId", "forged-doc")));
    }

    @Test
    void acceptsUrlDocumentWhenMetadataUrlMatchesAuthorizedAttachment() {
        DomainAgentRequest request = request(Map.of(
                "sceneParam", Map.of("docList", List.of(Map.of("url", "https://domain.example/files/invoice.pdf")))
        ), List.of(urlOnlyDocument()));

        Map<String, Object> wire = mapper.toWireRequest(request);

        assertThat(wire).containsKey("sceneParam");
    }

    @Test
    @SuppressWarnings("unchecked")
    void acceptsDocListWithoutAttachmentReferences() {
        DomainAgentRequest request = request(Map.of(
                "sceneParam", Map.of("docList", List.of(Map.of("docId", "domain-doc-001")))
        ), List.of());

        Map<String, Object> wire = mapper.toWireRequest(request);

        Map<String, Object> sceneParam = (Map<String, Object>) wire.get("sceneParam");
        assertThat(sceneParam.get("docList"))
                .isEqualTo(List.of(Map.of("docId", "domain-doc-001")));
    }

    @Test
    void acceptsMissingAndEmptyDocList() {
        assertThat(mapper.toWireRequest(request(Map.of(), List.of())))
                .doesNotContainKey("sceneParam");
        assertThat(mapper.toWireRequest(request(Map.of("sceneParam", Map.of()), List.of())))
                .containsEntry("sceneParam", Map.of());
        assertThat(mapper.toWireRequest(request(
                Map.of("sceneParam", Map.of("docList", List.of())), List.of())))
                .containsEntry("sceneParam", Map.of("docList", List.of()));
    }

    @Test
    void rejectsNullDocList() {
        Map<String, Object> sceneParam = new java.util.LinkedHashMap<>();
        sceneParam.put("docList", null);
        DomainAgentRequest request = request(Map.of("sceneParam", sceneParam), List.of());

        assertThatThrownBy(() -> mapper.toWireRequest(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("必须是 JSON array");
    }

    @Test
    void rejectsNonArrayDocList() {
        DomainAgentRequest request = request(
                Map.of("sceneParam", Map.of("docList", "domain-doc-001")), List.of());

        assertThatThrownBy(() -> mapper.toWireRequest(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("必须是 JSON array");
    }

    @Test
    void rejectsNonObjectDocListItem() {
        DomainAgentRequest request = request(
                Map.of("sceneParam", Map.of("docList", List.of("domain-doc-001"))), List.of());

        assertThatThrownBy(() -> mapper.toWireRequest(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("每一项必须是 JSON object");
    }

    @Test
    void rejectsDocListItemWithoutDocIdOrUrl() {
        DomainAgentRequest request = request(
                Map.of("sceneParam", Map.of("docList", List.of(Map.of("docName", "invoice.pdf")))), List.of());

        assertThatThrownBy(() -> mapper.toWireRequest(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("必须包含 docId 或 url");
    }

    @Test
    void enforcesDomainAgentAttachmentCountLimit() {
        properties.setMaxAttachments(1);
        DomainAgentRequest request = request(
                Map.of(), List.of(domainAgentDocument(), urlOnlyDocument()));

        assertThatThrownBy(() -> mapper.toWireRequest(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("附件数量超过上限: 1");
    }

    @Test
    void enabledShortTermMemoryOverridesClientMessagesAtRoot() {
        DomainAgentRequest request = new DomainAgentRequest(
                new UserContext("tenant1", "user1", "User One"),
                "session1",
                "run1",
                "skill-tax",
                "session1",
                "hello",
                List.of(),
                List.of(
                        new ConversationMemoryMessage("user", "历史问题", "skill-history"),
                        new ConversationMemoryMessage("assistant", "历史回答", "skill-history")),
                true,
                Map.of("messages", List.of(Map.of("role", "user", "content", "forged"))),
                RuntimeForwardHeaders.empty());

        Map<String, Object> wire = mapper.toWireRequest(request);

        assertThat(wire.get("messages")).isEqualTo(List.of(
                new ConversationMemoryMessage("user", "历史问题", "skill-history"),
                new ConversationMemoryMessage("assistant", "历史回答", "skill-history")));
        assertThat(wire).containsEntry("skillId", "skill-tax");
        var serialized = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(wire);
        assertThat(serialized.path("messages").get(0).path("skillId").asText()).isEqualTo("skill-history");
        assertThat(serialized.path("messages").get(1).path("skillId").asText()).isEqualTo("skill-history");
    }

    @Test
    void enabledShortTermMemorySendsEmptyMessagesArrayWithoutHistory() {
        DomainAgentRequest request = new DomainAgentRequest(
                new UserContext("tenant1", "user1", "User One"),
                "session1",
                "run1",
                "skill-tax",
                "session1",
                "hello",
                List.of(),
                List.of(),
                true,
                Map.of(),
                RuntimeForwardHeaders.empty());

        assertThat(mapper.toWireRequest(request)).containsEntry("messages", List.of());
    }

    @Test
    void disabledShortTermMemoryDoesNotAddMessagesField() {
        assertThat(mapper.toWireRequest(request(Map.of(), List.of())))
                .doesNotContainKey("messages");
    }

    @Test
    void missingTrustedMessageIdDoesNotForwardMetadataValue() {
        DomainAgentRequest request = new DomainAgentRequest(
                new UserContext("tenant1", "user1", "User One"),
                "session1",
                "run1",
                "skill-tax",
                "session1",
                "hello",
                List.of(),
                Map.of("messageId", "forged-message"),
                RuntimeForwardHeaders.empty());

        assertThat(mapper.toWireRequest(request)).doesNotContainKey("messageId");
    }

    private DomainAgentRequest request(Map<String, Object> metadata, List<UploadedDocument> documents) {
        return new DomainAgentRequest(
                new UserContext("tenant1", "user1", "User One"),
                "session1",
                "run1",
                "skill-tax",
                "session1",
                "hello",
                "msg-user-1",
                documents,
                List.of(),
                false,
                metadata,
                RuntimeForwardHeaders.empty()
        );
    }

    private UploadedDocument domainAgentDocument() {
        return document(
                "doc1",
                "domain-doc-001",
                DocumentSource.EDM_UPLOAD.name(),
                """
                        {
                          "providerCode": "api-store",
                          "providerDocument": {
                            "providerLocatorType": "DOC_ID",
                            "docId": "domain-doc-001",
                            "docName": "invoice.pdf",
                            "docRelativePath": "/domain/invoice.pdf",
                            "docSize": 19800,
                            "levelCode": "IP"
                          }
                        }
                        """
        );
    }

    private UploadedDocument urlOnlyDocument() {
        return document(
                "doc-url",
                "api-store-url:abcd",
                DocumentSource.S3_UPLOAD.name(),
                """
                        {
                          "providerCode": "api-store",
                          "providerDocument": {
                            "providerLocatorType": "URL",
                            "url": "https://domain.example/files/invoice.pdf",
                            "docName": "invoice.pdf",
                            "docSize": 19800
                          }
                        }
                        """
        );
    }

    private UploadedDocument document(String id, String objectKey, String source, String metadataJson) {
        Instant now = Instant.parse("2026-06-11T00:00:00Z");
        return new UploadedDocument(
                id,
                "tenant1",
                "user1",
                "session1",
                "invoice.pdf",
                "api-store",
                objectKey,
                "application/pdf",
                19800L,
                DocumentStatus.AVAILABLE.name(),
                source,
                null,
                metadataJson,
                now,
                now
        );
    }
}
