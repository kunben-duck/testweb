/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.runtime.relay;

import com.huawei.it.ex.one.application.config.AgentRuntimeForwardCookieProperties;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeCancelRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRequest;
import com.huawei.it.ex.one.application.integration.agent.ProactiveDispatch;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.agent.RuntimeSessionMode;
import com.huawei.it.ex.one.application.integration.agent.SkillUsageRecorder;
import com.huawei.it.ex.one.application.service.observation.AgentObservationRecorder;
import com.huawei.it.ex.one.common.error.SystemErrorCode;
import com.huawei.it.ex.one.common.error.SystemErrorLogEntry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.MessageCompletedEvent;
import com.huawei.it.ex.one.domain.routing.RelayOutputMode;
import com.huawei.it.ex.one.domain.routing.RuntimeProfile;
import com.huawei.it.ex.one.domain.runtime.RelayOutputModeMetadata;
import com.huawei.it.ex.one.domain.runtime.RuntimeProfileMetadata;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.channel.ChannelOption;
import reactor.core.Disposable;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.core.publisher.Sinks;
import reactor.netty.http.client.HttpClient;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.reactive.socket.client.WebSocketClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Relay WebSocket 协议实现。
 *
 * <p>每个 ChatService run 都建立一条短生命周期下游 WebSocket，先完成 {@code config} 阶段，再发送
 * {@code user-message} 或 {@code approval-response}。配置阶段 frame 只用于握手判定，不进入 ChatService
 * 标准事件流；业务阶段 frame 复用 {@link RelayRuntimeResponseNormalizer} 转为标准事件。</p>
 */
@Component
@EnableConfigurationProperties({RelayAgentProperties.class, AgentRuntimeForwardCookieProperties.class})
@ConditionalOnProperty(prefix = "financeex.agent-runtime.relay", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RelayWebSocketRuntimeAdapter implements RelayRuntimeProtocolAdapter {

    private AgentObservationRecorder observations = AgentObservationRecorder.DISABLED;
    private SkillUsageRecorder skillUsage = SkillUsageRecorder.NOOP;

    @Autowired(required = false)
    void setSkillUsageRecorder(SkillUsageRecorder recorder) {
        this.skillUsage = recorder;
    }

    @Autowired(required = false)
    void setObservationSupport(AgentObservationRecorder value) { this.observations = value; }

    private static final AppLogger log = AppLoggerFactory.getLogger(RelayWebSocketRuntimeAdapter.class);

    private final ObjectMapper objectMapper;
    private final RelayAgentProperties properties;
    private final AgentRuntimeForwardCookieProperties forwardCookieProperties;
    private final RelayRuntimeResponseNormalizer responseNormalizer;
    private final WebSocketClient webSocketClient;
    private final String delegateAppMode;
    private final String domainExpertAppMode;
    /** Active run -> outbound exchange, used only for best-effort Relay WS interrupt on stop/delete. */
    private final ConcurrentHashMap<String, ActiveRelayWebSocketExchange> activeExchanges = new ConcurrentHashMap<>();

    @Autowired
    public RelayWebSocketRuntimeAdapter(ObjectMapper objectMapper,
                                        RelayAgentProperties properties,
                                        AgentRuntimeForwardCookieProperties forwardCookieProperties,
                                        RelayRuntimeResponseNormalizer responseNormalizer) {
        this(objectMapper, properties, forwardCookieProperties, responseNormalizer, webSocketClient(properties));
    }

    RelayWebSocketRuntimeAdapter(ObjectMapper objectMapper,
                                 RelayAgentProperties properties,
                                 AgentRuntimeForwardCookieProperties forwardCookieProperties,
                                 RelayRuntimeResponseNormalizer responseNormalizer,
                                 WebSocketClient webSocketClient) {
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.forwardCookieProperties = forwardCookieProperties;
        this.responseNormalizer = responseNormalizer;
        this.webSocketClient = webSocketClient;
        this.delegateAppMode = requireText(
                websocketProperties().getAppMode(),
                "financeex.agent-runtime.relay.websocket.app-mode 不能为空");
        this.domainExpertAppMode = requireText(
                properties.getRelay().getDomainExpert().getAppMode(),
                "financeex.agent-runtime.relay.domain-expert.app-mode 不能为空");
    }

    @Override
    public Flux<ChatEvent> query(AgentRuntimeRequest request) {
        AtomicBoolean messageCompleted = new AtomicBoolean(false);
        Flux<ChatEvent> events = filterOutput(
                queryWithShortConnection(request, messageCompleted),
                RelayOutputModeMetadata.fromRoute(request == null ? null : request.routeTarget()));

        return events.concatWith(Mono.defer(() -> messageCompleted.get()
                        ? Mono.empty()
                        : Mono.just(MessageCompletedEvent.of(request.runId(), request.sessionId()))))
                .doOnError(ex -> logRelayFailure(
                        request.runId(), request.sessionId(), request.traceContext(), "relay.query", ex));
    }

    @Override
    public boolean supportsUserResponseContinuation() {
        return true;
    }

    @Override
    public Flux<ChatEvent> continueWithUserResponse(AgentRuntimeInteractionResponseRequest request) {
        AtomicBoolean messageCompleted = new AtomicBoolean(false);
        Flux<ChatEvent> events = filterOutput(
                interactionWithShortConnection(request, messageCompleted),
                RelayOutputModeMetadata.fromRunMetadata(
                        request == null ? Map.of() : request.runtimeMetadata()));
        return events.concatWith(Mono.defer(() -> messageCompleted.get()
                        ? Mono.empty()
                        : Mono.just(MessageCompletedEvent.of(request.runId(), request.sessionId()))))
                .doOnError(ex -> logRelayFailure(
                        request.runId(), request.sessionId(), request.traceContext(), "relay.interaction", ex));
    }

    private Flux<ChatEvent> filterOutput(Flux<ChatEvent> events, RelayOutputMode outputMode) {
        if (outputMode != RelayOutputMode.ANSWER_STREAM_ONLY) {
            return events;
        }
        return events.filter(this::answerStreamEvent);
    }

    private boolean answerStreamEvent(ChatEvent event) {
        if (event == null || event.type() == null) {
            return false;
        }
        if ("message.delta".equals(event.type())
                || "message.snapshot".equals(event.type())
                || "message.completed".equals(event.type())) {
            return true;
        }
        String sourceType = normalizedRelaySourceType(event);
        if ("runtime.metadata".equals(event.type())) {
            return "session-ready".equals(sourceType) || "session-state".equals(sourceType);
        }
        return "runtime.card".equals(event.type())
                && "approval-request".equals(sourceType)
                && "questionnaire".equalsIgnoreCase(textValue(event.payload().get("operation_type")));
    }

    private String normalizedRelaySourceType(ChatEvent event) {
        if (event.payload() == null) {
            return "";
        }
        String sourceType = textValue(event.payload().get("type"));
        if (sourceType == null) {
            sourceType = textValue(event.payload().get("sourceType"));
        }
        return RelayRuntimeResponseNormalizer.normalizeTypeName(sourceType);
    }

    private String textValue(Object value) {
        return value == null || String.valueOf(value).isBlank()
                ? null
                : String.valueOf(value).trim();
    }

    private void logRelayFailure(String runId, String sessionId, TraceContext traceContext,
                                 String operation, Throwable failure) {
        log.warn(SystemErrorLogEntry.builder(classifyRelayFailure(failure), "Relay WebSocket operation failed")
                .traceId(traceContext == null ? null : traceContext.traceId())
                .runId(runId)
                .sessionId(sessionId)
                .operation(operation)
                .build(), failure);
    }

    private SystemErrorCode classifyRelayFailure(Throwable failure) {
        Throwable cause = Exceptions.unwrap(failure);
        String message = cause == null || cause.getMessage() == null
                ? ""
                : cause.getMessage().toLowerCase(Locale.ROOT);
        String className = cause == null ? "" : cause.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        if (cause instanceof TimeoutException || message.contains("timeout") || message.contains("timed out")) {
            if (message.contains("heartbeat")) {
                return SystemErrorCode.RELAY_HEARTBEAT_TIMEOUT;
            }
            if (message.contains("max run") || message.contains("max_run")
                    || message.contains("run duration")) {
                return SystemErrorCode.RELAY_RUN_TIMEOUT;
            }
            if (className.contains("connect") || message.contains("connect timeout")) {
                return SystemErrorCode.RELAY_CONNECT_TIMEOUT;
            }
            return SystemErrorCode.RELAY_CONFIG_TIMEOUT;
        }
        if (cause instanceof RelayRuntimeSessionUnavailableException) {
            return SystemErrorCode.RELAY_SESSION_UNAVAILABLE;
        }
        if (message.contains("closed")) {
            return SystemErrorCode.RELAY_UNEXPECTED_CLOSED;
        }
        if (message.contains("handshake")) {
            return SystemErrorCode.RELAY_CONFIG_HANDSHAKE_FAILED;
        }
        if (message.contains("serialize") || message.contains("outbound") || message.contains("emit failed")) {
            return SystemErrorCode.RELAY_OUTBOUND_FAILED;
        }
        if (cause instanceof RelayRuntimeProtocolException) {
            return SystemErrorCode.RELAY_PROTOCOL_INVALID;
        }
        return SystemErrorCode.RELAY_ERROR;
    }

    private Flux<ChatEvent> queryWithShortConnection(AgentRuntimeRequest request, AtomicBoolean messageCompleted) {
        RuntimeProfileMetadata.Snapshot runtimeProfile = relayProfile(request);
        return Flux.create(sink -> {
            ShortRunExchange exchange = new ShortRunExchange(request.runId());
            registerActiveExchange(request.runId(), exchange);
            var observation = observations.begin(request.turnTraceContext(),
                    observationTarget(runtimeProfile, "QUERY", request.runtimeSessionId()));
            var subscription = executeWithOpeningHandshakeTimeout(
                    endpointUri(request), observedHeaders(request.forwardHeaders(), observation), request.runId(),
                    session -> {
                        Mono<Void> outbound = session.send(exchange.outbound(configMessage(request, runtimeProfile))
                                        .map(session::textMessage))
                                .doOnSuccess(ignored -> exchange.outboundFlushed())
                                .doOnError(exchange::outboundFailed);
                        Flux<String> frames = session.receive()
                                .map(WebSocketMessage::getPayloadAsText)
                                .doOnNext(frame -> validateFrameSize(frame, request.runId()))
                                .doOnNext(exchange::observeInbound);
                        Flux<ChatEvent> normalized = userMessageFrames(frames, request, exchange, runtimeProfile,
                                        ProactiveDispatch.current(sink.contextView(), request.runId()))
                                .transform(frameStream -> normalizeFrames(frameStream, request.runId(),
                                        request.sessionId(), messageCompleted))
                                .doOnNext(observation::event)
                                .doOnNext(sink::next)
                                .doFinally(signal -> exchange.completeSending());
                        return Mono.when(outbound, normalized.then());
                    })
                    .doOnError(observation::error)
                    .doFinally(observation::finish)
                    .doFinally(signal -> activeExchanges.remove(request.runId(), exchange))
                    .subscribe(null, sink::error, sink::complete);
            exchange.subscription(subscription);
            sink.onCancel(subscription::dispose);
            sink.onDispose(() -> {
                activeExchanges.remove(request.runId(), exchange);
                exchange.close(null);
            });
        }, FluxSink.OverflowStrategy.BUFFER);
    }

    private Flux<ChatEvent> interactionWithShortConnection(AgentRuntimeInteractionResponseRequest request,
                                                    AtomicBoolean messageCompleted) {
        RuntimeProfileMetadata.Snapshot runtimeProfile = relayProfile(request);
        return Flux.create(sink -> {
            ShortRunExchange exchange = new ShortRunExchange(request.runId());
            registerActiveExchange(request.runId(), exchange);
            var observation = observations.begin(request.turnTraceContext(),
                    observationTarget(runtimeProfile, "INTERACTION_RESPONSE", request.runtimeSessionId()));
            var subscription = executeWithOpeningHandshakeTimeout(
                    endpointUri(request.runId()), observedHeaders(request.forwardHeaders(), observation), request.runId(),
                    session -> {
                        Mono<Void> outbound = session.send(exchange.outbound(configMessage(request, runtimeProfile))
                                        .map(session::textMessage))
                                .doOnSuccess(ignored -> exchange.outboundFlushed())
                                .doOnError(exchange::outboundFailed);
                        Flux<String> frames = session.receive()
                                .map(WebSocketMessage::getPayloadAsText)
                                .doOnNext(frame -> validateFrameSize(frame, request.runId()))
                                .doOnNext(exchange::observeInbound);
                        Flux<ChatEvent> normalized = interactionResponseFrames(
                                        frames, request, exchange, runtimeProfile)
                                .transform(frameStream -> normalizeFrames(frameStream, request.runId(),
                                        request.sessionId(), messageCompleted))
                                .doOnNext(observation::event)
                                .doOnNext(sink::next)
                                .doFinally(signal -> exchange.completeSending());
                        return Mono.when(outbound, normalized.then());
                    })
                    .doOnError(observation::error)
                    .doFinally(observation::finish)
                    .doFinally(signal -> activeExchanges.remove(request.runId(), exchange))
                    .subscribe(null, sink::error, sink::complete);
            exchange.subscription(subscription);
            sink.onCancel(subscription::dispose);
            sink.onDispose(() -> {
                activeExchanges.remove(request.runId(), exchange);
                exchange.close(null);
            });
        }, FluxSink.OverflowStrategy.BUFFER);
    }

    private Flux<ChatEvent> normalizeFrames(Flux<String> frames, String runId, String sessionId,
                                            AtomicBoolean messageCompleted) {
        return frames
                .takeUntil(this::userTurnTerminalFrame)
                .concatMap(frame -> Flux.fromIterable(responseNormalizer.normalize(
                                runId, sessionId, frame))
                        // Relay 轮次只由 session-state 或问卷等待边界结束；其他兼容完成帧不得提前截断连接。
                        .filter(event -> !"message.completed".equals(event.type())))
                .doOnNext(event -> emitEvent(messageCompleted, event));
    }

    @Override
    public Mono<Void> cancel(AgentRuntimeCancelRequest request) {
        return Mono.defer(() -> {
                    if (request == null || request.runId() == null || request.runId().isBlank()) {
                        return Mono.empty();
                    }
                    ActiveRelayWebSocketExchange exchange = activeExchanges.get(request.runId());
                    if (exchange != null) {
                        log.info("Relay WebSocket interrupt uses active exchange. runId={}", request.runId());
                        var observation = observations.begin(request.turnTraceContext(), cancelObservationTarget(request));
                        return exchange.interrupt(request.runId())
                                .doOnSuccess(ignored -> observation.outcome("STOP_ACCEPTED"))
                                .doOnError(observation::error)
                                .doFinally(observation::finish);
                    }
                    // 跨实例或原连接已结束时，恢复同一个 Runtime session 发送 Stop，不新建业务会话。
                    return interruptViaResumeConnection(request);
                })
                .onErrorResume(ex -> {
                    String runId = request == null ? null : request.runId();
                    log.warn(SystemErrorLogEntry.builder(SystemErrorCode.RELAY_INTERRUPT_FAILED,
                                    "Relay WebSocket interrupt failed")
                            .runId(runId)
                            .operation("relay.interrupt")
                            .build(), ex);
                    return Mono.empty();
                })
                .then();
    }

    private Mono<Void> interruptViaResumeConnection(AgentRuntimeCancelRequest request) {
        if (blank(request.runtimeSessionId()) && blank(request.sessionId())) {
            log.debug("Relay WebSocket active exchange not found and session id is empty on cancel. runId={}",
                    request.runId());
            return Mono.empty();
        }
        String clientId = interruptClientId(request.runId());
        String relaySessionId = relaySessionIdForCancel(request);
        RuntimeProfileMetadata.Snapshot runtimeProfile = relayProfile(request);
        var observation = observations.begin(request.turnTraceContext(),
                observationTarget(runtimeProfile, "STOP", relaySessionId));
        return executeWithOpeningHandshakeTimeout(
                endpointUri(clientId), observedHeaders(request.forwardHeaders(), observation), request.runId(), session -> {
            Sinks.Many<String> outbound = Sinks.many().unicast().onBackpressureBuffer();
            Mono<Void> outboundSend = session.send(Flux.concat(
                            Mono.just(configMessage(request, runtimeProfile)), outbound.asFlux())
                    .map(session::textMessage));
            Flux<String> frames = session.receive()
                    .map(WebSocketMessage::getPayloadAsText)
                    .doOnNext(frame -> validateFrameSize(frame, request.runId()))
                    .timeout(websocketProperties().getIdleTimeout());
            Mono<Void> releaseInterrupt = waitForInterruptPausedAck(
                            frames,
                            outbound,
                            new InterruptWaitContext(request, clientId, relaySessionId, runtimeProfile))
                    .doFinally(signal -> outbound.tryEmitComplete())
                    .then(session.close())
                    .onErrorResume(error -> session.close().then(Mono.error(error)));
            log.info("Relay WebSocket interrupt opens temporary resume connection. runId={}, runtimeSessionId={}, clientId={}",
                    request.runId(), relaySessionId, clientId);
            return Mono.when(outboundSend, releaseInterrupt);
        }).doOnSuccess(ignored -> observation.outcome("STOP_ACCEPTED"))
                .doOnError(observation::error)
                .doFinally(observation::finish);
    }

    private Mono<Void> executeWithOpeningHandshakeTimeout(URI uri, HttpHeaders headers, String runId,
                                                           WebSocketHandler handler) {
        return Mono.defer(() -> {
            Sinks.One<Void> openingHandshakeCompleted = Sinks.one();
            Mono<Void> execution = webSocketClient.execute(uri, headers, session -> {
                openingHandshakeCompleted.tryEmitEmpty();
                return handler.handle(session);
            });
            // Upgrade 成功后 guard 转为静默等待，不能先完成并取消已经建立的业务 WebSocket。
            Mono<Void> openingHandshakeGuard = openingHandshakeCompleted.asMono()
                    .timeout(configHandshakeTimeout())
                    .onErrorMap(TimeoutException.class, ignored -> new RelayRuntimeProtocolException(
                            "RELAY_WS_CONFIG_TIMEOUT: Relay WebSocket opening handshake timed out. "
                                    + "stage=opening-handshake, runId=" + runId))
                    .then(Mono.never());
            return Mono.firstWithSignal(execution, openingHandshakeGuard);
        });
    }

    private Mono<Void> waitForInterruptPausedAck(
            Flux<String> frames,
            Sinks.Many<String> outbound,
            InterruptWaitContext context) {
        return Mono.create(sink -> new InterruptAckExchange(outbound, context, sink).start(frames));
    }

    /** One interrupt handshake and its timers; never shared between subscriptions. */
    private final class InterruptAckExchange {
        private final Sinks.Many<String> outbound;
        private final AgentRuntimeCancelRequest request;
        private final String clientId;
        private final String relaySessionId;
        private final RuntimeProfileMetadata.Snapshot runtimeProfile;
        private final MonoSink<Void> sink;
        private final AtomicBoolean done = new AtomicBoolean(false);
        private final AtomicBoolean configReady = new AtomicBoolean(false);
        private final AtomicBoolean interruptSent = new AtomicBoolean(false);
        private final AtomicReference<Disposable> frameSubscription = new AtomicReference<>();
        private final AtomicReference<Disposable> configTimeout = new AtomicReference<>();
        private final AtomicReference<Disposable> ackTimeout = new AtomicReference<>();

        private InterruptAckExchange(Sinks.Many<String> outbound, InterruptWaitContext context, MonoSink<Void> sink) {
            this.outbound = outbound;
            this.request = context.request();
            this.clientId = context.clientId();
            this.relaySessionId = context.relaySessionId();
            this.runtimeProfile = context.runtimeProfile();
            this.sink = sink;
        }

        private void start(Flux<String> frames) {
            configTimeout.set(Mono.delay(configHandshakeTimeout()).subscribe(ignored -> fail(
                    new RelayRuntimeProtocolException("RELAY_WS_CONFIG_TIMEOUT: Relay WebSocket interrupt config "
                            + "handshake timed out. runId=" + request.runId())), this::fail));
            frameSubscription.set(frames.subscribe(this::frame, this::fail, this::closed));
            sink.onDispose(this::cleanup);
        }

        private void cleanup() {
            Disposable configTimer = configTimeout.getAndSet(null);
            if (configTimer != null) {
                configTimer.dispose();
            }
            Disposable ackTimer = ackTimeout.getAndSet(null);
            if (ackTimer != null) {
                ackTimer.dispose();
            }
            Disposable subscription = frameSubscription.getAndSet(null);
            if (subscription != null) {
                subscription.dispose();
            }
        }

        private void fail(Throwable error) {
            if (done.compareAndSet(false, true)) {
                cleanup();
                sink.error(error);
            }
        }

        private void complete() {
            if (done.compareAndSet(false, true)) {
                cleanup();
                sink.success();
            }
        }

        private void frame(String frame) {
            if (done.get()) {
                return;
            }
            try {
                if (!configReady.get()) {
                    configFrame(frame);
                    return;
                }
                RelayRuntimeProtocolException failure = configHandshakeFailure(frame);
                if (failure != null) {
                    fail(failure);
                    return;
                }
                if (interruptPausedAckFrame(frame)) {
                    log.info("Relay WebSocket interrupt paused ack received. runId={}, runtimeSessionId={}, "
                                    + "clientId={}, interruptSent={}, pausedAck=true",
                            request.runId(), relaySessionId, clientId, interruptSent.get());
                    complete();
                }
            } catch (Throwable ex) {
                fail(ex);
            }
        }

        private void configFrame(String frame) {
            RelayRuntimeProtocolException configFailure = configHandshakeFailure(frame);
            if (configFailure != null) {
                fail(configFailure);
                return;
            }
            if (configHandshakeCompleteFrame(frame, runtimeProfile)) {
                configReady.set(true);
                Disposable configTimer = configTimeout.getAndSet(null);
                if (configTimer != null) {
                    configTimer.dispose();
                }
                emitInterrupt(outbound, request.runId());
                interruptSent.set(true);
                log.info("Relay WebSocket interrupt sent. runId={}, runtimeSessionId={}, clientId={}, interruptSent=true",
                        request.runId(), relaySessionId, clientId);
                ackTimeout.set(Mono.delay(interruptAckTimeout())
                        .subscribe(ignored -> acknowledgementTimedOut(), this::fail));
            }
        }

        private void acknowledgementTimedOut() {
            if (done.compareAndSet(false, true)) {
                cleanup();
                log.warn(SystemErrorLogEntry.builder(SystemErrorCode.RELAY_INTERRUPT_FAILED,
                                "Relay WebSocket interrupt acknowledgement timed out")
                        .runId(request.runId())
                        .sessionId(request.sessionId())
                        .operation("relay.interrupt.ack")
                        .attribute("runtimeSessionId", relaySessionId)
                        .attribute("clientId", clientId)
                        .build());
                sink.success();
            }
        }

        private void closed() {
            if (done.get()) {
                return;
            }
            if (!configReady.get()) {
                fail(new RelayRuntimeProtocolException("Relay WebSocket closed before interrupt config "
                        + "handshake completed. runId=" + request.runId()));
                return;
            }
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.RELAY_UNEXPECTED_CLOSED,
                            "Relay WebSocket interrupt connection closed before acknowledgement")
                    .runId(request.runId())
                    .sessionId(request.sessionId())
                    .operation("relay.interrupt.ack")
                    .attribute("runtimeSessionId", relaySessionId)
                    .attribute("clientId", clientId)
                    .attribute("interruptSent", interruptSent.get())
                    .build());
            complete();
        }
    }

    private void emitInterrupt(Sinks.Many<String> outbound, String runId) {
        Sinks.EmitResult result = outbound.tryEmitNext(stopAllAgentsMessage());
        if (result.isFailure()) {
            throw new RelayRuntimeProtocolException("Relay WebSocket interrupt outbound emit failed. runId="
                    + runId + ", result=" + result);
        }
        outbound.tryEmitComplete();
    }

    private void registerActiveExchange(String runId, ActiveRelayWebSocketExchange exchange) {
        if (runId == null || runId.isBlank() || exchange == null) {
            return;
        }
        activeExchanges.put(runId, exchange);
    }

    private Flux<String> userMessageFrames(Flux<String> frames, AgentRuntimeRequest request,
                                           ShortRunExchange exchange,
                                           RuntimeProfileMetadata.Snapshot runtimeProfile, ProactiveDispatch dispatch) {
        return businessFramesAfterConfig(frames, new BusinessFrameContext(
                request.runId(), exchange, businessMessage(request, runtimeProfile),
                dispatch != null ? () -> dispatch.submitted(runtimeProfile.roleName(), false) : () -> recordExpertUsage(
                        runtimeProfile, request.tenantId(), request.userId(), request.globalUserId()),
                runtimeProfile));
    }

    private Flux<String> interactionResponseFrames(Flux<String> frames, AgentRuntimeInteractionResponseRequest request,
                                            ShortRunExchange exchange,
                                            RuntimeProfileMetadata.Snapshot runtimeProfile) {
        return businessFramesAfterConfig(frames, new BusinessFrameContext(
                request.runId(), exchange, approvalResponseMessage(request), () -> {
                    request.dispatchState().markResponseDispatched();
                    recordExpertUsage(runtimeProfile, request.tenantId(), request.userId(), request.globalUserId());
                }, runtimeProfile));
    }

    private void recordExpertUsage(RuntimeProfileMetadata.Snapshot profile, String tenantId, String userId,
                                   Long globalUserId) {
        if (profile.profile() == RuntimeProfile.DOMAIN_EXPERT) {
            skillUsage.record(tenantId, userId, globalUserId, SkillUsageRecorder.TargetType.DOMAIN_EXPERT,
                    profile.roleName());
        }
    }

    private Flux<String> businessFramesAfterConfig(Flux<String> frames, BusinessFrameContext context) {
        return Flux.create(sink -> new BusinessFrameExchange(context, sink).start(frames),
                FluxSink.OverflowStrategy.BUFFER);
    }

    /** State and callbacks for one config handshake and its subsequent business stream. */
    private final class BusinessFrameExchange {
        private final String runId;
        private final ShortRunExchange exchange;
        private final String initialBusinessMessage;
        private final Runnable initialBusinessMessageDispatched;
        private final RuntimeProfileMetadata.Snapshot runtimeProfile;
        private final FluxSink<String> sink;
        private final AtomicBoolean done = new AtomicBoolean(false);
        private final AtomicBoolean userMessageReleased = new AtomicBoolean(false);
        private final AtomicBoolean responseStarted = new AtomicBoolean(false);
        private final AtomicBoolean terminalFrameSeen = new AtomicBoolean(false);
        private final AtomicReference<Disposable> frameSubscription = new AtomicReference<>();
        private final AtomicReference<Disposable> handshakeTimeout = new AtomicReference<>();
        private final AtomicReference<Disposable> heartbeatTimer = new AtomicReference<>();
        private final AtomicReference<Disposable> livenessTimer = new AtomicReference<>();
        private final AtomicReference<Disposable> maxRunTimer = new AtomicReference<>();
        private final AtomicLong lastInboundNanos = new AtomicLong(System.nanoTime());

        private BusinessFrameExchange(BusinessFrameContext context, FluxSink<String> sink) {
            this.runId = context.runId();
            this.exchange = context.exchange();
            this.initialBusinessMessage = context.initialBusinessMessage();
            this.initialBusinessMessageDispatched = context.initialBusinessMessageDispatched();
            this.runtimeProfile = context.runtimeProfile();
            this.sink = sink;
        }

        private void start(Flux<String> frames) {
            handshakeTimeout.set(Mono.delay(configHandshakeTimeout())
                    .subscribe(ignored -> {
                        if (userMessageReleased.compareAndSet(false, true)) {
                            fail(new RelayRuntimeProtocolException("RELAY_WS_CONFIG_TIMEOUT: Relay WebSocket "
                                    + "config handshake timed out. runId=" + runId));
                        }
                    }, this::fail));
            frameSubscription.set(frames.subscribe(this::frame, this::fail, this::closed));
            sink.onDispose(() -> {
                done.set(true);
                cleanup();
            });
        }

        private void cleanup() {
            disposeAndClear(handshakeTimeout);
            disposeAndClear(heartbeatTimer);
            disposeAndClear(livenessTimer);
            disposeAndClear(maxRunTimer);
            disposeAndClear(frameSubscription);
        }

        private void fail(Throwable error) {
            if (done.compareAndSet(false, true)) {
                cleanup();
                sink.error(error);
            }
        }

        private void complete() {
            if (done.compareAndSet(false, true)) {
                cleanup();
                sink.complete();
            }
        }

        private void frame(String frame) {
            if (done.get()) {
                return;
            }
            if (!userMessageReleased.get()) {
                configFrame(frame);
                return;
            }
            lastInboundNanos.set(System.nanoTime());
            if (!shouldEmitUserResponseFrame(frame, responseStarted)) {
                return;
            }
            if (userTurnTerminalFrame(frame)) {
                terminalFrameSeen.set(true);
            }
            sink.next(frame);
        }

        private void configFrame(String frame) {
            RelayRuntimeProtocolException configFailure = configHandshakeFailure(frame);
            if (configFailure != null && userMessageReleased.compareAndSet(false, true)) {
                fail(configFailure);
                return;
            }
            if (configHandshakeCompleteFrame(frame, runtimeProfile)
                    && userMessageReleased.compareAndSet(false, true)) {
                Disposable handshake = handshakeTimeout.getAndSet(null);
                if (handshake != null) {
                    handshake.dispose();
                }
                /*
                 * session-ready 是 config 阶段唯一完成信号，也携带 Relay 确认的 session_id。
                 * adapter 仅放行该受控 metadata，用于持久化 run 与 RuntimeBinding 的
                 * runtimeSessionId；其他 config 初始化帧继续隔离，避免污染用户回答流。
                 */
                if (sessionReadyFrame(frame)) {
                    sink.next(frame);
                }
                try {
                    exchange.send(initialBusinessMessage);
                    initialBusinessMessageDispatched.run();
                    startRunControls(new RunControlContext(exchange, runId, heartbeatTimer, livenessTimer,
                            maxRunTimer, lastInboundNanos, this::fail));
                } catch (RuntimeException ex) {
                    fail(ex);
                }
            }
        }

        private void closed() {
            if (!userMessageReleased.get()) {
                fail(new RelayRuntimeProtocolException("Relay WebSocket closed before config handshake "
                        + "completed. runId=" + runId));
                return;
            }
            if (terminalFrameSeen.get()) {
                complete();
                return;
            }
            fail(new RelayRuntimeProtocolException("RELAY_WS_CLOSED_BEFORE_TERMINAL: Relay WebSocket "
                    + "closed before terminal session-state. runId=" + runId));
        }
    }

    private void disposeAndClear(AtomicReference<Disposable> disposableReference) {
        Disposable disposable = disposableReference.getAndSet(null);
        if (disposable != null) {
            disposable.dispose();
        }
    }

    private void startRunControls(RunControlContext context) {
        context.lastInboundNanos().set(System.nanoTime());
        context.heartbeatTimer().set(Flux.interval(heartbeatInterval()).subscribe(ignored -> {
            try {
                context.exchange().send(heartbeatMessage());
            } catch (Throwable ex) {
                context.fail().accept(ex);
            }
        }, context.fail()));
        Duration heartbeatResponseTimeout = heartbeatResponseTimeout();
        if (!heartbeatResponseTimeout.isZero() && !heartbeatResponseTimeout.isNegative()) {
            context.livenessTimer().set(Flux.interval(livenessCheckInterval(heartbeatResponseTimeout)).subscribe(ignored -> {
                long elapsedNanos = System.nanoTime() - context.lastInboundNanos().get();
                if (elapsedNanos < durationToNanos(heartbeatResponseTimeout)) {
                    return;
                }
                // 已确认心跳响应超时后先停止周期发送，避免 stop 关闭 outbound 后旧心跳覆盖真实超时原因。
                disposeAndClear(context.heartbeatTimer());
                try {
                    context.exchange().interrupt(context.runId());
                } catch (Throwable ex) {
                    log.warn(SystemErrorLogEntry.builder(SystemErrorCode.RELAY_INTERRUPT_FAILED,
                                    "Relay interrupt failed after heartbeat timeout")
                            .runId(context.runId())
                            .operation("relay.heartbeat-timeout.interrupt")
                            .build(), ex);
                }
                context.fail().accept(new RelayRuntimeProtocolException("RELAY_WS_HEARTBEAT_RESPONSE_TIMEOUT: Relay "
                        + "WebSocket heartbeat response timed out. runId=" + context.runId()
                        + ", timeout=" + heartbeatResponseTimeout));
            }, context.fail()));
        }
        context.maxRunTimer().set(Mono.delay(maxRunDuration()).subscribe(ignored -> {
            try {
                context.exchange().interrupt(context.runId());
            } catch (Throwable ex) {
                log.warn(SystemErrorLogEntry.builder(SystemErrorCode.RELAY_INTERRUPT_FAILED,
                                "Relay interrupt failed after maximum run duration")
                        .runId(context.runId())
                        .operation("relay.max-duration.interrupt")
                        .build(), ex);
            }
            context.fail().accept(new RelayRuntimeProtocolException("RELAY_WS_MAX_RUN_DURATION_EXCEEDED: Relay WebSocket "
                    + "run exceeded max duration. runId=" + context.runId()
                    + ", maxRunDuration=" + maxRunDuration()));
        }, context.fail()));
    }

    private boolean shouldEmitUserResponseFrame(String frame, AtomicBoolean responseStarted) {
        if (lateConfigFrame(frame)) {
            return false;
        }
        if (heartbeatFrame(frame)) {
            return false;
        }
        if (userTurnTerminalFrame(frame)) {
            return true;
        }
        if (responseStarted.get()) {
            return true;
        }
        if (userResponseStartFrame(frame)) {
            responseStarted.set(true);
            return true;
        }
        return false;
    }

    private void emitEvent(AtomicBoolean messageCompleted, ChatEvent event) {
        if ("message.completed".equals(event.type())) {
            messageCompleted.set(true);
        }
    }

    private String configMessage(AgentRuntimeRequest request, RuntimeProfileMetadata.Snapshot runtimeProfile) {
        String relaySessionId = relaySessionIdForQuery(request);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("sessionMode", request.runtimeSessionMode() == RuntimeSessionMode.NEW ? "new" : "resume");
        config.put("sessionId", relaySessionId);
        config.put("uid", request.userId());
        putTraceId(config, request.traceContext());
        config.put("supports_incremental_recovery", true);
        config.put("appMode", runtimeProfile.appMode());
        putDomainExpertRoleName(config, runtimeProfile);
        return toJson(Map.of("type", "config", "config", Map.copyOf(config)));
    }

    private String configMessage(AgentRuntimeCancelRequest request,
                                 RuntimeProfileMetadata.Snapshot runtimeProfile) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("sessionMode", "resume");
        config.put("sessionId", relaySessionIdForCancel(request));
        config.put("uid", request.userId());
        putTraceId(config, request.traceContext());
        config.put("supports_incremental_recovery", true);
        config.put("appMode", runtimeProfile.appMode());
        putDomainExpertRoleName(config, runtimeProfile);
        return toJson(Map.of("type", "config", "config", Map.copyOf(config)));
    }

    private String configMessage(AgentRuntimeInteractionResponseRequest request,
                                 RuntimeProfileMetadata.Snapshot runtimeProfile) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("sessionMode", "resume");
        config.put("sessionId", blank(request.runtimeSessionId()) ? request.sessionId() : request.runtimeSessionId());
        config.put("uid", request.userId());
        putTraceId(config, request.traceContext());
        config.put("supports_incremental_recovery", true);
        config.put("appMode", runtimeProfile.appMode());
        putDomainExpertRoleName(config, runtimeProfile);
        return toJson(Map.of("type", "config", "config", Map.copyOf(config)));
    }

    private void putDomainExpertRoleName(Map<String, Object> config,
                                         RuntimeProfileMetadata.Snapshot runtimeProfile) {
        if (runtimeProfile.profile() == RuntimeProfile.DOMAIN_EXPERT) {
            config.put("roleName", runtimeProfile.roleName());
        }
    }

    private String businessMessage(AgentRuntimeRequest request,
                                   RuntimeProfileMetadata.Snapshot runtimeProfile) {
        // Profile/roleName 来自可信路由或 Binding；Config 与业务帧必须选择同一模式，不由 metadata 覆盖。
        return runtimeProfile.profile() == RuntimeProfile.DOMAIN_EXPERT
                ? expertMessage(request, runtimeProfile)
                : userMessage(request);
    }

    private String userMessage(AgentRuntimeRequest request) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "user-message");
        message.put("content", messageContent(request));
        if (request.memoryContext() != null && request.memoryContext().shortTermEnabled()) {
            message.put("messages", request.memoryContext().agentRuntimeMessages());
        }
        putTraceId(message, request.traceContext());
        Map<String, Object> metadata = RelayRuntimeWireRequestMapper.relayMetadata(
                request.metadata(), request.userAccount(), request.globalUserId());
        if (!metadata.isEmpty()) {
            message.put("metadata", metadata);
        }
        return toJson(message);
    }

    private String expertMessage(AgentRuntimeRequest request,
                                 RuntimeProfileMetadata.Snapshot runtimeProfile) {
        // Config 和专家业务帧统一使用 roleName；不修改 Relay 入站事件的既有字段命名。
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "chat_expert");
        message.put("roleName", runtimeProfile.roleName());
        message.put("content", messageContent(request));
        if (request.memoryContext() != null && request.memoryContext().shortTermEnabled()) {
            message.put("messages", request.memoryContext().agentRuntimeMessages());
        }
        putTraceId(message, request.traceContext());
        Map<String, Object> metadata = RelayRuntimeWireRequestMapper.relayMetadata(
                request.metadata(), request.userAccount(), request.globalUserId());
        if (!metadata.isEmpty()) {
            message.put("metadata", metadata);
        }
        return toJson(message);
    }

    private String messageContent(AgentRuntimeRequest request) {
        String content = request.message() == null ? "" : request.message();
        if (!content.isBlank()) {
            return content;
        }
        String fileNames = request.documents().stream()
                .map(document -> document.originalName())
                .filter(name -> name != null && !name.isBlank())
                .collect(Collectors.joining("，"));
        return fileNames.isEmpty() ? content : "[用户上传文件] " + fileNames;
    }

    private void putTraceId(Map<String, Object> target, TraceContext traceContext) {
        if (target != null && traceContext != null && traceContext.hasTraceId()) {
            target.put("traceId", traceContext.traceId());
        }
    }

    private String approvalResponseMessage(AgentRuntimeInteractionResponseRequest request) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "approval-response");
        message.put("request_id", request.approvalId());
        message.put("approved", booleanValue(request.responsePayload().get("approved")));
        message.put("scope", stringOrDefault(request.responsePayload().get("scope"), "once"));
        Object answers = request.responsePayload().get("questionnaireAnswers");
        if (answers instanceof Map<?, ?> answerMap) {
            message.put("questionnaire_answers", relayQuestionnaireAnswers(answerMap));
        } else {
            message.put("questionnaire_answers", Map.of());
        }
        if (request.askUserQuestionnaire()) {
            Map<String, Object> submitted = new LinkedHashMap<>(request.questionnaireMetadata());
            submitted.remove("userAccount");
            submitted.remove("globalUserId");
            Map<String, Object> metadata = RelayRuntimeWireRequestMapper.relayMetadata(
                    submitted, request.userAccount(), request.globalUserId());
            if (!metadata.isEmpty()) {
                message.put("metadata", metadata);
            }
        }
        return toJson(message);
    }

    private Map<String, Object> relayQuestionnaireAnswers(Map<?, ?> answerMap) {
        if (answerMap.containsKey("ignoredQuestions")) {
            Map<String, Object> answers = new LinkedHashMap<>();
            if (answerMap.get("label") instanceof Map<?, ?> labels && !labels.isEmpty()) {
                answers.put("label", labels);
            }
            answers.put("ignore", Boolean.TRUE.equals(answerMap.get("ignore")));
            answers.put("ignored_questions", answerMap.get("ignoredQuestions"));
            return answers;
        }
        if (answerMap.containsKey("label")) {
            // 前端仍只提交 label；Relay 新协议要求正常回答显式声明未忽略问卷。
            Map<String, Object> answers = new LinkedHashMap<>();
            answers.put("label", answerMap.get("label"));
            answers.put("ignore", false);
            return answers;
        }
        if (answerMap.containsKey("ignore")) {
            return Map.of("ignore", answerMap.get("ignore"));
        }
        return Map.of();
    }

    private boolean booleanValue(Object value) {
        return value instanceof Boolean bool ? bool : Boolean.parseBoolean(String.valueOf(value));
    }

    private String stringOrDefault(Object value, String defaultValue) {
        if (value == null || String.valueOf(value).isBlank()) {
            return defaultValue;
        }
        return String.valueOf(value);
    }

    private String stopAllAgentsMessage() {
        return toJson(Map.of("type", "stop_all_agents"));
    }

    private String heartbeatMessage() {
        return toJson(Map.of("type", "heartbeat"));
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new RelayRuntimeProtocolException("Failed to serialize Relay WebSocket request: " + ex.getMessage());
        }
    }

    private String relaySessionIdForQuery(AgentRuntimeRequest request) {
        if (request.runtimeSessionMode() == RuntimeSessionMode.NEW) {
            return request.sessionId();
        }
        return blank(request.runtimeSessionId()) ? request.sessionId() : request.runtimeSessionId();
    }

    private String relaySessionIdForCancel(AgentRuntimeCancelRequest request) {
        return blank(request.runtimeSessionId()) ? request.sessionId() : request.runtimeSessionId();
    }

    private RuntimeProfileMetadata.Snapshot relayProfile(AgentRuntimeRequest request) {
        Map<String, Object> bindingMetadata = request == null || request.bindingMetadata() == null
                ? Map.of()
                : request.bindingMetadata();
        if (bindingMetadata.containsKey(RuntimeProfileMetadata.PROFILE_KEY)) {
            return RuntimeProfileMetadata.bindingSnapshot(
                    bindingMetadata, delegateAppMode, domainExpertAppMode);
        }
        RuntimeProfile routeProfile = request == null || request.routeTarget() == null
                ? RuntimeProfile.DELEGATE
                : request.routeTarget().runtimeProfile();
        String runtimeRoleName = request == null || request.routeTarget() == null
                ? null
                : request.routeTarget().runtimeRoleName();
        return configuredProfile(routeProfile, runtimeRoleName);
    }

    private RuntimeProfileMetadata.Snapshot relayProfile(AgentRuntimeInteractionResponseRequest request) {
        return RuntimeProfileMetadata.requestSnapshot(
                request == null ? Map.of() : request.runtimeMetadata(),
                delegateAppMode, domainExpertAppMode);
    }

    private RuntimeProfileMetadata.Snapshot relayProfile(AgentRuntimeCancelRequest request) {
        return RuntimeProfileMetadata.requestSnapshot(
                request == null ? Map.of() : request.metadata(),
                delegateAppMode, domainExpertAppMode);
    }

    private RuntimeProfileMetadata.Snapshot configuredProfile(
            RuntimeProfile runtimeProfile,
            String runtimeRoleName) {
        Map<String, Object> metadata = RuntimeProfileMetadata.bindingMetadata(
                runtimeProfile, delegateAppMode, domainExpertAppMode, runtimeRoleName);
        return RuntimeProfileMetadata.bindingSnapshot(
                metadata, delegateAppMode, domainExpertAppMode);
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private URI endpointUri(AgentRuntimeRequest request) {
        String clientId = request.runId() == null || request.runId().isBlank()
                ? UUID.randomUUID().toString()
                : request.runId();
        return endpointUri(clientId);
    }

    private String interruptClientId(String runId) {
        String prefix = runId == null || runId.isBlank() ? "run" : runId;
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return prefix + "-interrupt-" + suffix;
    }

    private URI endpointUri(String clientId) {
        String configured = websocketProperties().getUrl();
        String base = requireText(configured, "financeex.agent-runtime.relay.websocket.url 不能为空");
        String uri = base.contains("{clientId}")
                ? base.replace("{clientId}", clientId)
                : appendPathSegment(base, clientId);
        return URI.create(uri);
    }

    private String requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(message);
        }
        return value.trim();
    }

    private String appendPathSegment(String base, String segment) {
        return base.endsWith("/") ? base + segment : base + "/" + segment;
    }

    private AgentObservationRecorder.Target observationTarget(
            RuntimeProfileMetadata.Snapshot profile, String operation, String sessionId) {
        return new AgentObservationRecorder.Target(
                "RELAY", profile.profile().name(), operation, profile.roleName(), sessionId);
    }

    private AgentObservationRecorder.Target cancelObservationTarget(
            AgentRuntimeCancelRequest request) {
        try { return observationTarget(relayProfile(request), "STOP", request.runtimeSessionId()); }
        catch (RuntimeException ignored) {
            return new AgentObservationRecorder.Target(
                    "RELAY", null, "STOP", null, request.runtimeSessionId());
        }
    }

    private HttpHeaders observedHeaders(RuntimeForwardHeaders forwardHeaders,
            AgentObservationRecorder.Scope observation) {
        HttpHeaders headers = outboundHeaders(forwardHeaders);
        observation.headers(headers);
        return headers;
    }

    private HttpHeaders outboundHeaders(RuntimeForwardHeaders forwardHeaders) {
        HttpHeaders headers = new HttpHeaders();
        if (forwardCookieProperties.isEnabled()
                && forwardHeaders != null && forwardHeaders.hasCookie()) {
            headers.set(HttpHeaders.COOKIE, forwardHeaders.cookieHeader());
        }
        return headers;
    }

    private boolean configHandshakeCompleteFrame(
            String frame,
            RuntimeProfileMetadata.Snapshot runtimeProfile) {
        if (frame == null || frame.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            String type = RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("type")));
            if ("session-ready".equals(type)) {
                return true;
            }
            // 专家协议允许用明确的 system ready 文案完成 config；普通 Delegate 仍只接受 session-ready。
            return runtimeProfile.profile() == RuntimeProfile.DOMAIN_EXPERT
                    && "system".equals(type)
                    && systemReadyContent(root);
        } catch (JsonProcessingException ex) {
            return false;
        }
    }

    private boolean sessionReadyFrame(String frame) {
        if (frame == null || frame.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            return "session-ready".equals(
                    RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("type"))));
        } catch (JsonProcessingException ex) {
            return false;
        }
    }

    private boolean systemReadyContent(JsonNode root) {
        String content = text(root == null ? null : root.path("content"));
        return content != null && content.contains("Ready to chat");
    }

    private RelayRuntimeProtocolException configHandshakeFailure(String frame) {
        if (frame == null || frame.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            String type = RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("type")));
            if (!"error".equals(type) && !"clear-session".equals(type) && !"session-mismatch".equals(type)
                    && !hasErrorPayload(root)) {
                return null;
            }
            String failureMessage = configFailureMessage(root, type);
            if (runtimeSessionUnavailable(type, failureMessage)) {
                return new RelayRuntimeSessionUnavailableException(
                        "Relay WebSocket config handshake failed: " + failureMessage);
            }
            return new RelayRuntimeProtocolException("Relay WebSocket config handshake failed: " + failureMessage);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    private boolean runtimeSessionUnavailable(String type, String failureMessage) {
        if ("clear-session".equals(type)) {
            return true;
        }
        String normalized = failureMessage == null ? "" : failureMessage.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("session")
                && (normalized.contains("not found") || normalized.contains("corrupt"));
    }

    private boolean hasErrorPayload(JsonNode root) {
        JsonNode error = root == null ? null : root.get("error");
        return error != null && !error.isNull() && !(error.isTextual() && error.asText("").isBlank());
    }

    private String configFailureMessage(JsonNode root, String type) {
        String message = text(root.path("error_message"));
        if (message == null) {
            message = text(root.path("message"));
        }
        if (message == null) {
            message = text(root.path("reason"));
        }
        if (message == null) {
            message = text(root.path("error_code"));
        }
        if (message == null) {
            JsonNode error = root.get("error");
            if (error != null && error.isObject()) {
                message = text(error.path("message"));
                if (message == null) {
                    message = text(error.path("reason"));
                }
                if (message == null) {
                    message = text(error.path("code"));
                }
            } else if (error != null && !error.isNull()) {
                message = error.asText(null);
            }
        }
        return (type == null || type.isBlank() ? "unknown" : type) + (message == null ? "" : ": " + message);
    }

    private boolean lateConfigFrame(String frame) {
        if (frame == null || frame.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            String type = RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("type")));
            return "config".equals(type);
        } catch (JsonProcessingException ex) {
            return false;
        }
    }

    private boolean heartbeatFrame(String frame) {
        if (frame == null || frame.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            String type = RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("type")));
            return "heartbeat".equals(type) || "heartbeat-response".equals(type);
        } catch (JsonProcessingException ex) {
            return false;
        }
    }

    private boolean ordinaryTerminalFrame(String frame) {
        if (frame == null || frame.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            String type = text(root.path("type"));
            if (!"session-state".equals(RelayRuntimeResponseNormalizer.normalizeTypeName(type))) {
                return false;
            }
            String state = text(root.path("state"));
            if (state == null) {
                return false;
            }
            return ordinaryTerminalState(state);
        } catch (JsonProcessingException ex) {
            return false;
        }
    }

    private boolean userTurnTerminalFrame(String frame) {
        return ordinaryTerminalFrame(frame) || questionnaireApprovalRequestFrame(frame);
    }

    private boolean questionnaireApprovalRequestFrame(String frame) {
        if (frame == null || frame.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            String type = RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("type")));
            if (!"approval-request".equals(type)) {
                return false;
            }
            String operationType = text(root.path("operation_type"));
            /*
             * Relay 会在 questionnaire approval-request 后挂起等待用户输入，未必继续发送
             * session-state=waiting_user_input。将该帧作为用户轮次终态，才能让上层补齐
             * message.completed/run.waiting_user，并固化澄清卡片历史。
             */
            return "questionnaire".equalsIgnoreCase(operationType);
        } catch (JsonProcessingException ex) {
            return false;
        }
    }

    private boolean interruptPausedAckFrame(String frame) {
        if (frame == null || frame.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            String type = RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("type")));
            if (!"session-state".equals(type)) {
                return false;
            }
            String state = RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("state")));
            return "paused".equals(state);
        } catch (JsonProcessingException ex) {
            return false;
        }
    }

    private boolean ordinaryTerminalState(String state) {
        String normalizedState = RelayRuntimeResponseNormalizer.normalizeTypeName(state);
        // idle 仅表示 Relay 当前空闲，后续仍可能继续输出，不能据此提前结束本轮。
        return "completed".equals(normalizedState)
                || "waiting-user-input".equals(normalizedState)
                || "paused".equals(normalizedState);
    }

    private boolean userResponseStartFrame(String frame) {
        if (frame == null || frame.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(frame);
            String type = RelayRuntimeResponseNormalizer.normalizeTypeName(text(root.path("type")));
            if ("session-state".equals(type)) {
                return responseStartingSessionState(text(root.path("state")));
            }
            return switch (type) {
                case "relay-start",
                        "agent",
                        "agent-call",
                        "agent-reasoning",
                        "tool-structured-result",
                        "generate-response",
                        "approval-request",
                        "approval-result",
                        "approval-response" -> true;
                default -> type.startsWith("thinking-") || type.startsWith("tool-");
            };
        } catch (JsonProcessingException ex) {
            /*
             * Relay 普通问答阶段应返回 JSON frame。若下游返回纯文本，仍按业务响应处理，
             * 避免因缺少 relay-start 丢失答案；normalizer 会按纯文本增量处理。
             */
            return true;
        }
    }

    private boolean responseStartingSessionState(String state) {
        String normalizedState = RelayRuntimeResponseNormalizer.normalizeTypeName(state);
        return "waiting-user-input".equals(normalizedState) || "paused".equals(normalizedState);
    }

    private void validateFrameSize(String frame, String runId) {
        int maxBytes = maxFrameBytes();
        int actualBytes = frame == null ? 0 : frame.getBytes(StandardCharsets.UTF_8).length;
        if (actualBytes > maxBytes) {
            throw new RelayRuntimeProtocolException("Relay WebSocket frame exceeds max size. runId="
                    + runId + ", maxBytes=" + maxBytes + ", actualBytes=" + actualBytes);
        }
    }

    private int maxFrameBytes() {
        DataSize size = websocketProperties().getMaxFrameBytes();
        if (size == null || size.toBytes() <= 0) {
            throw new IllegalArgumentException("financeex.agent-runtime.relay.websocket.max-frame-bytes must be greater than 0");
        }
        if (size.toBytes() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "financeex.agent-runtime.relay.websocket.max-frame-bytes must not exceed "
                            + Integer.MAX_VALUE + " bytes");
        }
        return (int) size.toBytes();
    }

    private RelayAgentProperties.WebSocket websocketProperties() {
        return properties.getRelay().getWebsocket();
    }

    private Duration configHandshakeTimeout() {
        Duration timeout = websocketProperties().getConfigHandshakeTimeout();
        return timeout == null || timeout.isZero() || timeout.isNegative()
                ? Duration.ofSeconds(10)
                : timeout;
    }

    private Duration interruptAckTimeout() {
        Duration timeout = websocketProperties().getInterruptAckTimeout();
        return timeout == null || timeout.isZero() || timeout.isNegative()
                ? Duration.ofSeconds(5)
                : timeout;
    }

    private Duration maxRunDuration() {
        Duration duration = websocketProperties().getMaxRunDuration();
        return duration == null || duration.isZero() || duration.isNegative()
                ? Duration.ofMinutes(30)
                : duration;
    }

    private Duration heartbeatInterval() {
        Duration interval = websocketProperties().getHeartbeatInterval();
        return interval == null || interval.isZero() || interval.isNegative()
                ? Duration.ofSeconds(20)
                : interval;
    }

    private Duration heartbeatResponseTimeout() {
        Duration timeout = websocketProperties().getHeartbeatResponseTimeout();
        return timeout == null ? Duration.ofSeconds(90) : timeout;
    }

    private Duration livenessCheckInterval(Duration heartbeatResponseTimeout) {
        Duration interval = heartbeatInterval();
        return interval.compareTo(heartbeatResponseTimeout) > 0 ? heartbeatResponseTimeout : interval;
    }

    private long durationToNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException ex) {
            return Long.MAX_VALUE;
        }
    }

    private interface ActiveRelayWebSocketExchange {
        Mono<Void> interrupt(String runId);
    }

    /** 跨实例 stop 临时连接在 config 与中断确认阶段使用的不可变上下文。 */
    private record InterruptWaitContext(
            AgentRuntimeCancelRequest request,
            String clientId,
            String relaySessionId,
            RuntimeProfileMetadata.Snapshot runtimeProfile) {
    }

    /** config 完成后释放首个业务帧所需的不可变上下文。 */
    private record BusinessFrameContext(
            String runId,
            ShortRunExchange exchange,
            String initialBusinessMessage,
            Runnable initialBusinessMessageDispatched,
            RuntimeProfileMetadata.Snapshot runtimeProfile) {
    }

    private record RunControlContext(ShortRunExchange exchange,
                                     String runId,
                                     AtomicReference<Disposable> heartbeatTimer,
                                     AtomicReference<Disposable> livenessTimer,
                                     AtomicReference<Disposable> maxRunTimer,
                                     AtomicLong lastInboundNanos,
                                     Consumer<Throwable> fail) {
    }

    private final class ShortRunExchange implements ActiveRelayWebSocketExchange {
        private final String runId;
        private final Sinks.Many<String> outbound = Sinks.many().unicast().onBackpressureBuffer();
        private final Sinks.One<Void> interruptCompletion = Sinks.one();
        private final AtomicReference<Disposable> subscription = new AtomicReference<>();
        private final AtomicReference<Throwable> outboundFailure = new AtomicReference<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean interruptRequested = new AtomicBoolean(false);
        private final AtomicBoolean outboundFlushed = new AtomicBoolean(false);
        private final AtomicBoolean pausedObserved = new AtomicBoolean(false);

        private ShortRunExchange(String runId) {
            this.runId = runId;
        }

        Flux<String> outbound(String configMessage) {
            return Flux.concat(Mono.just(configMessage), outbound.asFlux());
        }

        void subscription(Disposable disposable) {
            subscription.set(disposable);
        }

        void send(String message) {
            synchronized (this) {
                if (closed.get()) {
                    throw new RelayRuntimeProtocolException("Relay WebSocket short connection is closed. runId=" + runId);
                }
                Sinks.EmitResult result = outbound.tryEmitNext(message);
                if (result.isFailure()) {
                    throw new RelayRuntimeProtocolException("Relay WebSocket outbound emit failed: " + result);
                }
            }
        }

        void completeSending() {
            synchronized (this) {
                outbound.tryEmitComplete();
            }
        }

        void outboundFlushed() {
            outboundFlushed.set(true);
            completeInterruptIfConfirmed();
        }

        void outboundFailed(Throwable failure) {
            outboundFailure.compareAndSet(null, failure);
            if (interruptRequested.get()) {
                interruptCompletion.tryEmitError(failure);
            }
        }

        void observeInbound(String frame) {
            if (interruptRequested.get() && interruptPausedAckFrame(frame)) {
                pausedObserved.set(true);
                completeInterruptIfConfirmed();
            }
        }

        @Override
        public Mono<Void> interrupt(String requestedRunId) {
            if (requestedRunId == null || !requestedRunId.equals(runId)) {
                return Mono.empty();
            }
            if (closed.get()) {
                return Mono.empty();
            }
            if (interruptRequested.compareAndSet(false, true)) {
                try {
                    send(stopAllAgentsMessage());
                } catch (Throwable failure) {
                    interruptCompletion.tryEmitError(failure);
                } finally {
                    completeSending();
                }
            }
            Throwable failure = outboundFailure.get();
            if (failure != null) {
                interruptCompletion.tryEmitError(failure);
            } else {
                completeInterruptIfConfirmed();
            }
            return interruptCompletion.asMono()
                    .timeout(interruptAckTimeout())
                    .doOnError(TimeoutException.class, ignored -> log.warn(
                            SystemErrorLogEntry.builder(SystemErrorCode.RELAY_INTERRUPT_FAILED,
                                            "Relay active WebSocket interrupt confirmation timed out")
                                    .runId(runId)
                                    .operation("relay.interrupt.active-confirmation")
                                    .build()));
        }

        private void completeInterruptIfConfirmed() {
            if (interruptRequested.get() && (outboundFlushed.get() || pausedObserved.get())) {
                interruptCompletion.tryEmitEmpty();
            }
        }

        void close(Throwable cause) {
            Disposable disposable;
            synchronized (this) {
                if (!closed.compareAndSet(false, true)) {
                    return;
                }
                if (cause == null) {
                    outbound.tryEmitComplete();
                } else {
                    outbound.tryEmitError(cause);
                }
                if (interruptRequested.get()) {
                    Throwable interruptFailure = cause == null
                            ? new RelayRuntimeProtocolException(
                                    "Relay WebSocket closed before interrupt confirmation. runId=" + runId)
                            : cause;
                    interruptCompletion.tryEmitError(interruptFailure);
                }
                disposable = subscription.getAndSet(null);
            }
            if (disposable != null) {
                disposable.dispose();
            }
        }
    }

    private String text(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String value = node.asText(null);
        return value == null || value.isBlank() ? null : value;
    }

    private static WebSocketClient webSocketClient(RelayAgentProperties properties) {
        RelayAgentProperties.WebSocket websocket = properties.getRelay().getWebsocket();
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis(websocket.getConnectTimeout()));
        ReactorNettyWebSocketClient client = new ReactorNettyWebSocketClient(httpClient);
        client.setMaxFramePayloadLength(maxFrameBytes(websocket.getMaxFrameBytes()));
        return client;
    }

    private static int connectTimeoutMillis(Duration timeout) {
        Duration safeTimeout = timeout == null || timeout.isZero() || timeout.isNegative()
                ? Duration.ofSeconds(5)
                : timeout;
        long millis = safeTimeout.toMillis();
        return millis > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(1L, millis);
    }

    private static int maxFrameBytes(DataSize size) {
        if (size == null || size.toBytes() <= 0) {
            throw new IllegalArgumentException("financeex.agent-runtime.relay.websocket.max-frame-bytes must be greater than 0");
        }
        if (size.toBytes() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "financeex.agent-runtime.relay.websocket.max-frame-bytes must not exceed "
                            + Integer.MAX_VALUE + " bytes");
        }
        return (int) size.toBytes();
    }
}
