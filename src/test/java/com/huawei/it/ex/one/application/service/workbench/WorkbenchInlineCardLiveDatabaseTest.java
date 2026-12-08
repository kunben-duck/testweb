/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchMonthlyCloseFixture.ZHOU;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.test.StepVerifier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.List;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchInlineCardLiveDatabaseTest {
    @Test
    void liveStepSubscriberReceivesTheCommittedCardAndResumesAtTheNextCard() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            var ingress = fixture.app.getBean(WorkbenchTaskIngress.class);
            var live = fixture.app.getBean(WorkbenchTaskLive.class);
            var queries = fixture.app.getBean(WorkbenchTaskQueries.class);
            var created = fixture.app.getBean(WorkbenchTaskCreation.class).create(fixture.request("01"));
            String task = created.response().required("taskId").textValue();
            ingress.sync(task, fixture.request("03"));
            var topic = new WorkbenchTaskLive.Topic(task, "s1");
            var process = queries.process(ZHOU, task, topic.stepId(), null, 10);
            long baseline = WorkbenchTaskLive.sequence(process.required("lastOutputSeq").textValue());
            var wait = fixture.request("07");
            var cards = ((ObjectNode) wait.at("/changes/0/data")).putArray("humanConfirmations");
            for (String id : List.of("invoice", "voucher")) {
                var card = cards.addObject().put("cardId", id).put("cardType", "decision");
                card.putArray("visibleUserIds").add(ZHOU.ownerUserId());
                card.putObject("data").putArray("options").addObject().put("value", id).put("label", "Approve " + id);
            }
            String invoiceCardUrl = "https://finance.example/render/invoice";
            ((ObjectNode) cards.get(0)).put("cardUrl", invoiceCardUrl);

            StepVerifier.create(live.follow(ZHOU, topic, baseline))
                    .expectNextMatches(WorkbenchTaskLive.Delivery::idle)
                    .then(() -> ingress.sync(task, wait))
                    .assertNext(delivery -> {
                        assertCard(delivery, topic, baseline + 1, "invoice");
                        assertThat(delivery.envelope().at("/details/event/payload/cardUrl").textValue()).isEqualTo(invoiceCardUrl);
                    })
                    .thenCancel().verify(Duration.ofSeconds(10));

            StepVerifier.create(live.follow(ZHOU, topic, baseline + 1))
                    .assertNext(delivery -> {
                        assertCard(delivery, topic, baseline + 2, "voucher");
                        assertThat(delivery.envelope().at("/details/event/payload/cardUrl").isMissingNode()).isTrue();
                    })
                    .thenCancel().verify(Duration.ofSeconds(10));
        }
    }

    private static void assertCard(WorkbenchTaskLive.Delivery delivery, WorkbenchTaskLive.Topic topic, long offset, String cardId) {
        var envelope = delivery.envelope();
        assertThat(envelope.required("topicId").textValue()).isEqualTo(topic.id());
        assertThat(envelope.required("offset").textValue()).isEqualTo(Long.toString(offset));
        var event = envelope.at("/details/event");
        assertThat(event.required("kind").textValue()).isEqualTo("STEP_OUTPUT");
        assertThat(event.required("type").textValue()).isEqualTo("runtime.card");
        assertThat(event.at("/payload/cardId").textValue()).isEqualTo(cardId);
        assertThat(event.at("/payload/waitEventId").textValue()).isEqualTo("wait-1");
        assertThat(event.at("/payload/data/options/0/value").textValue()).isEqualTo(cardId);
        assertThat(event.at("/payload/data/options/0/label").textValue()).isEqualTo("Approve " + cardId);
        assertThat(event.required("payload").has("visibleUserIds")).isFalse();
    }
}
