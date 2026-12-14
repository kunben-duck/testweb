/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.runtime.domainagent;

import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentCancelRequest;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentClient;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentQuestionnaire;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.service.observation.AgentObservationRecorder;
import com.huawei.it.ex.one.common.error.SystemErrorCode;
import com.huawei.it.ex.one.common.error.SystemErrorLogEntry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.observation.TurnTraceContext;

import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 配置化 DomainAgent HTTP adapter。
 *
 * <p>DomainAgent 是前端显式选择的财经领域 Agent。ChatService 只负责路由、鉴权和附件引用校验；
 * 下游 chat body 使用前端 {@code metadata} 的安全副本，不在后端重组业务字段。</p>
 */
@Component
@EnableConfigurationProperties(DomainAgentProperties.class)
public class ConfiguredDomainAgentClient implements DomainAgentClient {

    private AgentObservationRecorder observations = AgentObservationRecorder.DISABLED;

    @Autowired(required = false)
    void setObservationSupport(AgentObservationRecorder value) { this.observations = value; }

    private static final AppLogger log = AppLoggerFactory.getLogger(ConfiguredDomainAgentClient.class);

    private final WebClient.Builder webClientBuilder;
    private final DomainAgentProperties properties;
    private final DomainAgentChatRequestMapper requestMapper;
    private final DomainAgentResponseNormalizer responseNormalizer;

    public ConfiguredDomainAgentClient(WebClient.Builder webClientBuilder,
                                       DomainAgentProperties properties,
                                       DomainAgentChatRequestMapper requestMapper,
                                       DomainAgentResponseNormalizer responseNormalizer) {
        this.webClientBuilder = webClientBuilder;
        this.properties = properties;
        this.requestMapper = requestMapper;
        this.responseNormalizer = responseNormalizer;
    }

    @Override
    public Flux<ChatEvent> query(DomainAgentRequest request) {
        validate();
        Flux<ChatEvent> dispatch = Flux.defer(() -> {
            Map<String, Object> body = requestMapper.toWireRequest(request);
            return exchange(new ExchangeRequest(request.runId(), request.sessionId(), body,
                    request.forwardHeaders(), () -> { }, request.turnTraceContext(),
                    new AgentObservationRecorder.Target(
                            "DOMAIN_AGENT", null, "QUERY", request.domainAgentId(), request.runtimeSessionId())));
        });
        return requestMapper.checksTaskOwnership() ? dispatch.subscribeOn(Schedulers.boundedElastic()) : dispatch;
    }

    @Override
    public Flux<ChatEvent> continueWithUserResponse(AgentRuntimeInteractionResponseRequest request) {
        validate();
        Map<String, Object> body = requestMapper.toInteractionWireRequest(request);
        return exchange(new ExchangeRequest(request.runId(), request.sessionId(), body, request.forwardHeaders(),
                request.dispatchState()::markResponseDispatched, request.turnTraceContext(),
                new AgentObservationRecorder.Target(
                        "DOMAIN_AGENT", null, "INTERACTION_RESPONSE", String.valueOf(body.get("skillId")),
                        request.runtimeSessionId())));
    }

    private record ExchangeRequest(String runId, String sessionId, Map<String, Object> body,
                                   RuntimeForwardHeaders forwardHeaders, Runnable onSubmit,
                                   TurnTraceContext context,
                                   AgentObservationRecorder.Target target) { }

    private Flux<ChatEvent> exchange(ExchangeRequest request) {
        String runId = request.runId();
        String sessionId = request.sessionId();
        return Flux.defer(() -> {
            var observation = observations.begin(request.context(), request.target());
            Flux<ChatEvent> source = Flux.defer(() -> {
                DomainAgentResponseNormalizer.DomainAgentStreamState streamState = responseNormalizer.newStreamState();
                DomainAgentUtf8StreamDecoder utf8Decoder = new DomainAgentUtf8StreamDecoder();
                // HTTP 提交开始后无法证明答案未送达，失败时不得自动重发问卷答案。
                request.onSubmit().run();
                var response = postChat(request, observation)
                        /*
                         * DomainAgent 使用非标准的 "message: {...}" 私有 eventStream 帧。WebClient 在
                         * text/event-stream 下按标准 SSE 解码 String 时只认 data 行，可能吞掉 message 行。
                         * 因此这里读取原始 DataBuffer，再交给 DomainAgentResponseNormalizer 兼容 message/data/plain JSON。
                         */
                        .bodyToFlux(DataBuffer.class)
                        .timeout(properties.getStreamIdleTimeout(), Flux.error(domainAgentTimeout(
                                "IDLE", properties.getStreamIdleTimeout())))
                        .map(utf8Decoder::decode);
                // Any workbench chat response can reference a task and require an ownership query.
                if (requestMapper.checksTaskOwnership()) {
                    response = response.publishOn(Schedulers.boundedElastic(), 1);
                }
                return response
                        .concatWith(Mono.fromSupplier(utf8Decoder::finish))
                        .flatMapIterable(chunk -> responseNormalizer.normalize(
                                runId, sessionId, chunk, streamState))
                        .concatWith(Flux.defer(() -> Flux.fromIterable(
                                responseNormalizer.finish(runId, sessionId, streamState))))
                        /*
                         * DomainAgent 的 endFlag=true 已经映射为 message.completed。收到后主动闭合本轮流，
                         * 避免下游 HTTP 连接未关闭时持续占用本机 bulkhead 和 WebClient 资源。
                         */
                        .doOnNext(observation::event)
                        .takeUntil(event -> "message.completed".equals(event.type())
                                || "run.async_running".equals(event.type())
                                || DomainAgentQuestionnaire.isRequest(event));
            });
            return enforceDomainAgentTotalDeadline(source)
                    .doOnError(observation::error)
                    .doFinally(observation::finish)
                    .doOnError(ex -> log.warn(SystemErrorLogEntry.builder(classifyDomainAgentFailure(ex),
                                    "DomainAgent response stream failed")
                            .runId(runId)
                            .sessionId(sessionId)
                            .operation("domain-agent.query")
                            .build(), ex));
        });
    }

    private WebClient.ResponseSpec postChat(ExchangeRequest request, AgentObservationRecorder.Scope observation) {
        var calendar = request.forwardHeaders() == null ? null : request.forwardHeaders().calendarInvocation();
        String url = fullUrl(properties.getChatPath());
        if (calendar != null && (!url.startsWith("https://") || !request.body().containsKey("scheduleTrigger"))) {
            throw new IllegalStateException("Delegated credentials require a trusted HTTPS calendar query");
        }
        WebClient.Builder builder = webClientBuilder;
        if (request.body().containsKey("workbenchAction") || calendar != null) {
            builder = builder.clone().clientConnector(ControlTransport.CONNECTOR);
        }
        if (calendar != null) {
            builder.defaultCookies(Map::clear).defaultHeaders(headers -> headers.remove(HttpHeaders.COOKIE));
        }
        WebClient client = builder.build();
        return client.post().uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_NDJSON, MediaType.APPLICATION_JSON)
                .headers(headers -> {
                    applyOutboundHeaders(headers, request.forwardHeaders());
                    if (calendar != null) {
                        headers.remove(HttpHeaders.COOKIE);
                        headers.setBearerAuth(calendar.takeBearer());
                    }
                    observation.headers(headers);
                })
                .bodyValue(request.body()).retrieve()
                .onStatus(status -> calendar != null && !status.is2xxSuccessful(),
                        response -> response.releaseBody().thenReturn(new IllegalStateException("Calendar query rejected")));
    }

    private static final class ControlTransport {
        // Use shared Netty resources, but never replay this side-effecting POST after a connection reset.
        private static final ReactorClientHttpConnector CONNECTOR =
                new ReactorClientHttpConnector(HttpClient.create().compress(true).disableRetry(true));
    }

    @Override
    public Mono<Void> cancel(DomainAgentCancelRequest request) {
        if (!properties.isEnabled() || properties.getStopPath() == null || properties.getStopPath().isBlank()) {
            return Mono.empty();
        }
        Map<String, Object> body = Map.of(
                "runId", request.runId(),
                "sessionId", request.sessionId(),
                "skillId", request.domainAgentId() == null ? "" : request.domainAgentId(),
                "reason", request.reason() == null ? "" : request.reason()
        );
        return Mono.defer(() -> {
            var observation = observations.begin(request.turnTraceContext(),
                    new AgentObservationRecorder.Target(
                            "DOMAIN_AGENT", null, "STOP", request.domainAgentId(), request.runtimeSessionId()));
            return webClientBuilder.build()
                    .post()
                    .uri(fullUrl(properties.getStopPath()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> {
                        applyOutboundHeaders(headers, request.forwardHeaders());
                        observation.headers(headers);
                    })
                    .bodyValue(body)
                    .retrieve()
                    .onStatus(status -> !status.is2xxSuccessful(), response -> response.createException())
                    .bodyToMono(Void.class)
                    .timeout(properties.requiredStopTimeout())
                    .doOnSuccess(ignored -> observation.outcome("STOP_ACCEPTED"))
                    .doOnError(observation::error)
                    .doFinally(observation::finish)
                    .onErrorResume(ex -> {
                        log.warn(SystemErrorLogEntry.builder(SystemErrorCode.DOMAIN_AGENT_CANCEL_FAILED,
                                        "DomainAgent cancellation request failed")
                                .runId(request.runId())
                                .sessionId(request.sessionId())
                                .operation("domain-agent.cancel")
                                .build(), ex);
                        return Mono.empty();
                    });
        });
    }

    private void validate() {
        if (!properties.isEnabled()) {
            throw new IllegalStateException("DOMAIN_AGENT_DISABLED: DomainAgent 服务未启用");
        }
        if (properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
            throw new IllegalStateException("DOMAIN_AGENT_BASE_URL_MISSING: DomainAgent 服务地址未配置");
        }
    }

    private void applyOutboundHeaders(HttpHeaders headers, RuntimeForwardHeaders forwardHeaders) {
        String referer = properties.normalizedReferer();
        if (!referer.isBlank()) {
            headers.set(HttpHeaders.REFERER, referer);
        }
        if (forwardHeaders == null || !forwardHeaders.hasCookie()) {
            return;
        }
        /*
         * Cookie 只作为 DomainAgent 出站 HTTP 请求头透传。DomainAgent wire body 来自
         * 已校验的前端 metadata，不包含 forwardHeaders，避免企业登录态落入请求体、
         * metadata、事件 payload 或日志。
         */
        headers.set(HttpHeaders.COOKIE, forwardHeaders.cookieHeader());
    }

    private String fullUrl(String path) {
        String baseUrl = properties.getBaseUrl().trim();
        String nextPath = path == null ? "" : path.trim();
        if (nextPath.startsWith("http://") || nextPath.startsWith("https://")) {
            return nextPath;
        }
        if (baseUrl.endsWith("/") && nextPath.startsWith("/")) {
            return baseUrl.substring(0, baseUrl.length() - 1) + nextPath;
        }
        if (!baseUrl.endsWith("/") && !nextPath.startsWith("/")) {
            return baseUrl + "/" + nextPath;
        }
        return baseUrl + nextPath;
    }

    private Flux<ChatEvent> enforceDomainAgentTotalDeadline(Flux<ChatEvent> source) {
        Duration timeout = properties.getStreamTotalTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return source;
        }
        return Flux.create(sink -> {
            AtomicBoolean terminated = new AtomicBoolean(false);
            var timer = Schedulers.parallel().schedule(() -> {
                if (terminated.compareAndSet(false, true) && !sink.isCancelled()) {
                    sink.error(domainAgentTimeout("TOTAL", timeout));
                }
            }, Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            var upstream = source.subscribe(
                    event -> {
                        if (!terminated.get() && !sink.isCancelled()) {
                            sink.next(event);
                        }
                    },
                    error -> {
                        if (terminated.compareAndSet(false, true) && !sink.isCancelled()) {
                            timer.dispose();
                            sink.error(error);
                        }
                    },
                    () -> {
                        if (terminated.compareAndSet(false, true) && !sink.isCancelled()) {
                            timer.dispose();
                            sink.complete();
                        }
                    });
            sink.onDispose(() -> {
                terminated.set(true);
                timer.dispose();
                upstream.dispose();
            });
        });
    }

    private TimeoutException domainAgentTimeout(String type, Duration timeout) {
        return new TimeoutException("DomainAgent stream " + type + " timeout after " + timeout);
    }

    private SystemErrorCode classifyDomainAgentFailure(Throwable failure) {
        Throwable cause = Exceptions.unwrap(failure);
        if (cause instanceof TimeoutException) {
            return SystemErrorCode.DOMAIN_AGENT_TIMEOUT;
        }
        if (cause instanceof DomainAgentProtocolException) {
            return SystemErrorCode.PROTOCOL_INVALID;
        }
        if (cause instanceof WebClientResponseException response) {
            if (response.getStatusCode().value() == 429) {
                return SystemErrorCode.DOMAIN_AGENT_RATE_LIMITED;
            }
            return response.getStatusCode().is5xxServerError()
                    ? SystemErrorCode.DOMAIN_AGENT_HTTP_SERVER_ERROR
                    : SystemErrorCode.DOMAIN_AGENT_HTTP_CLIENT_ERROR;
        }
        if (cause instanceof WebClientRequestException) {
            return SystemErrorCode.DOMAIN_AGENT_UNAVAILABLE;
        }
        return SystemErrorCode.DOMAIN_AGENT_STREAM_FAILED;
    }
}
