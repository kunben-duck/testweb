/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import com.huawei.it.ex.one.application.integration.trace.TraceContextProvider;
import com.huawei.it.ex.one.application.service.chat.ProactiveRunApplicationService;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.interfaces.ApiExceptionHandler.ApiErrorResponse;
import com.huawei.it.ex.one.interfaces.chat.dto.ProactiveRunRequest;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/** Service-only route. The enterprise gateway authorizes delegation to the requested tenant and user. */
@RestController
public class ProactiveRunController {
    static final String PATH = "/v1/internal/chat/proactive-runs";
    private final ProactiveRunApplicationService service;
    private final ChatRequestTranslator translator;
    private final RuntimeForwardHeaderExtractor headers;
    private final TraceContextProvider traces;
    private final ObjectMapper mapper;

    public ProactiveRunController(ProactiveRunApplicationService service, ChatRequestTranslator translator,
                                   RuntimeForwardHeaderExtractor headers, TraceContextProvider traces, ObjectMapper mapper) {
        this.service = service;
        this.translator = translator;
        this.headers = headers;
        this.traces = traces;
        this.mapper = mapper;
    }

    @PostMapping(value = PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<Receipt> start(@RequestBody byte[] body,
                               @RequestHeader(value = HttpHeaders.COOKIE, required = false) String cookie) {
        ProactiveRunRequest input = ProactiveRunRequest.parse(mapper, body);
        return service.start(input.targetUser(), trace(), translator.toCommand(input.firstQuestion()),
                        headers.fromCookieHeader(cookie), input.origin())
                .map(result -> new Receipt(result.sessionId(), result.runId(), "ACCEPTED"))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private TraceContext trace() {
        try {
            return traces.resolve();
        } catch (RuntimeException unavailable) {
            return TraceContext.empty();
        }
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiErrorResponse> unavailable(IllegalStateException exception) {
        String message = String.valueOf(exception.getMessage());
        boolean limited = message.startsWith("RUN_RATE_LIMITED") || message.startsWith("TENANT_RUN_CONCURRENCY")
                || message.startsWith("PROACTIVE_RUN_CONCURRENCY_EXCEEDED");
        HttpStatus status = limited ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(new ApiErrorResponse(Instant.now(), PATH, status.value(),
                status.getReasonPhrase(), limited ? "RUN_LIMITED" : "PROACTIVE_START_FAILED", "主动调用未确认受理"));
    }

    public record Receipt(String sessionId, String runId, String status) { }
}
