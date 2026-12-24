/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat.websocket;

import com.huawei.it.ex.one.application.config.ChatStreamProperties;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationBus;
import com.huawei.it.ex.one.application.service.chat.ChatStreamApplicationService;
import com.huawei.it.ex.one.application.service.chat.StreamRecoveryRequiredException;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchCardAnswers;
import com.huawei.it.ex.one.common.error.SystemErrorCode;
import com.huawei.it.ex.one.common.error.SystemErrorLogEntry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;
import com.huawei.it.ex.one.interfaces.chat.ChatEventTranslator;
import com.huawei.it.ex.one.interfaces.chat.ChatTurnStreamTranslator;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatEventDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatWebSocketEnvelopeDto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 前端 WebSocket 协议服务。
 *
 * <p>该服务承载 FinanceEX 前端 WebSocket 的业务协议：连接鉴权、presence、run topic
 * 订阅、乱序恢复提示和订阅释放。它不依赖 WebFlux 或 Servlet 具体连接类型，
 * 因此同一套协议可同时被 {@link ChatWebSocketHandler} 和 {@link ChatServletWebSocketHandler}
 * 复用。</p>
 */
@Component
public class ChatWebSocketProtocolService {
    private static final AppLogger log = AppLoggerFactory.getLogger(ChatWebSocketProtocolService.class);

    private final PermissionChecker permissionChecker;
    private final ChatStreamApplicationService chatStreamService;
    private final LocalWebSocketConnectionRegistry connectionRegistry;
    private final ChatEventTranslator eventTranslator;
    private final ChatTurnStreamTranslator turnStreamTranslator;
    private final ChatStreamProperties chatStreamProperties;
    private final ObjectMapper objectMapper;
    private UserNotificationBus notificationBus;
    private WorkbenchTaskTopicSubscriptions workbenchTaskTopics;
    private WorkbenchCardAnswers workbenchCardAnswers;

    @Autowired(required = false)
    void setWorkbenchCardAnswers(WorkbenchCardAnswers workbenchCardAnswers) {
        this.workbenchCardAnswers = workbenchCardAnswers;
    }

    @Autowired(required = false)
    void setWorkbenchTaskTopics(WorkbenchTaskTopicSubscriptions workbenchTaskTopics) { this.workbenchTaskTopics = workbenchTaskTopics; }

    @Autowired
    void setNotificationBus(UserNotificationBus notificationBus) {
        this.notificationBus = notificationBus;
    }

    public ChatWebSocketProtocolService(PermissionChecker permissionChecker,
                                        ChatStreamApplicationService chatStreamService,
                                        LocalWebSocketConnectionRegistry connectionRegistry,
                                        ChatEventTranslator eventTranslator,
                                        ChatTurnStreamTranslator turnStreamTranslator,
                                        ChatStreamProperties chatStreamProperties,
                                        ObjectMapper objectMapper) {
        this.permissionChecker = permissionChecker;
        this.chatStreamService = chatStreamService;
        this.connectionRegistry = connectionRegistry;
        this.eventTranslator = eventTranslator;
        this.turnStreamTranslator = turnStreamTranslator;
        this.chatStreamProperties = chatStreamProperties;
        this.objectMapper = objectMapper;
    }

    /**
     * 注册已经完成入口鉴权的 WebSocket 连接。
     *
     * <p>该方法不得读取 {@code AuthContextProvider} 或企业 ThreadLocal。MVC/Servlet 模式下，
     * 用户身份必须由 handshake interceptor 在 HTTP upgrade 前解析并固化；WebFlux 模式下，
     * 也必须由入口 handler 解析后显式传入。</p>
     *
     * @param connectionId 当前物理 WebSocket 连接 ID。
     * @param user 入口阶段解析出的用户身份快照。
     * @return 当前连接的用户身份快照。
     */
    public UserContext open(String connectionId, UserContext user) {
        if (user == null) {
            throw new SecurityException("WebSocket 用户身份缺失");
        }
        permissionChecker.checkChatPermission(user);
        connectionRegistry.register(connectionId, user);
        return user;
    }

    /**
     * 关闭 WebSocket 连接并释放全部订阅。
     *
     * @param connectionId 当前物理 WebSocket 连接 ID。
     * @param user 连接建立时解析出的用户身份快照。
     */
    public void close(String connectionId, UserContext user) {
        connectionRegistry.unregister(connectionId);
    }

    /**
     * 判断连接是否空闲超时。
     *
     * @param connectionId 当前物理 WebSocket 连接 ID。
     * @param idleTimeout 空闲阈值。
     * @return true 表示连接应由入口 handler 主动关闭。
     */
    public boolean idleForLongerThan(String connectionId, Duration idleTimeout) {
        return connectionRegistry.idleForLongerThan(connectionId, idleTimeout);
    }

    /**
     * 处理一帧客户端文本控制消息。
     *
     * @param connectionId 当前物理 WebSocket 连接 ID。
     * @param user 连接建立时解析出的用户身份快照。
     * @param outbound 出站 envelope 通道。
     * @param payload 客户端文本帧。
     * @return 当前控制消息处理完成信号。
     */
    public Mono<Void> handleTextMessage(String connectionId, UserContext user,
                                        ChatWebSocketOutbound outbound, String payload) {
        JsonNode root;
        try {
            root = objectMapper.readTree(payload);
        } catch (Exception ex) {
            outbound.emit(ChatWebSocketEnvelopeDto.error(null, "BAD_WS_MESSAGE", ex.getMessage()));
            return Mono.empty();
        }
        String commandId = root.path("id").asText(null);
        if (!root.hasNonNull("type")) {
            outbound.emit(ChatWebSocketEnvelopeDto.error(commandId, "BAD_WS_MESSAGE", "WebSocket 仅支持控制消息"));
            return Mono.empty();
        }
        return handleCommandMessage(connectionId, user, outbound, root, commandId);
    }

    private Mono<Void> handleCommandMessage(String connectionId, UserContext user,
                                            ChatWebSocketOutbound outbound,
                                            JsonNode root, String commandId) {
        String type = root.path("type").asText("");
        if ("connect".equals(type)) {
            String presence = presenceState(root.path("presence"));
            connectionRegistry.updatePresence(connectionId, presence);
            outbound.emit(ChatWebSocketEnvelopeDto.reply(commandId,
                    Map.of("type", "connect", "connectionId", connectionId, "presence", presence)));
            return Mono.empty();
        }
        if ("presence".equals(type)) {
            String state = root.path("state").asText("foreground");
            connectionRegistry.updatePresence(connectionId, state);
            outbound.emit(ChatWebSocketEnvelopeDto.reply(commandId, Map.of("type", "presence", "state", state)));
            return Mono.empty();
        }
        if ("subscribe".equals(type)) {
            return subscribe(connectionId, user, outbound, root, commandId);
        }
        if ("subscribe-user-notifications".equals(type)) {
            return subscribeUserNotifications(connectionId, user, outbound, commandId);
        }
        if ("unsubscribe-user-notifications".equals(type)) {
            connectionRegistry.unsubscribeUserNotifications(connectionId, null);
            outbound.emit(ChatWebSocketEnvelopeDto.reply(commandId, Map.of("type", type)));
            return Mono.empty();
        }
        if ("unsubscribe".equals(type)) {
            String topicId = root.path("topicId").asText(null);
            if (topicId == null || topicId.isBlank()) {
                outbound.emit(ChatWebSocketEnvelopeDto.error(commandId, "BAD_WS_MESSAGE", "topicId 不能为空"));
                return Mono.empty();
            }
            connectionRegistry.unsubscribe(connectionId, topicId);
            outbound.emit(ChatWebSocketEnvelopeDto.reply(commandId, Map.of("type", "unsubscribe", "topicId", topicId)));
            return Mono.empty();
        }
        outbound.emit(ChatWebSocketEnvelopeDto.error(commandId, "BAD_WS_MESSAGE",
                "不支持的 WebSocket command type: " + type));
        return Mono.empty();
    }

    private Mono<Void> subscribeUserNotifications(String connectionId, UserContext user,
            ChatWebSocketOutbound outbound, String commandId) {
        return Mono.defer(() -> {
            LocalWebSocketConnectionRegistry.NotificationSubscription subscription =
                    connectionRegistry.userNotifications(connectionId);
            if (subscription.startOnce()) {
                try {
                    subscription.add(notificationBus.subscribe(
                                    new UserNotificationRecipient(user.tenantId(), user.ownerUserId()),
                                    notificationConsumer(connectionId, user, outbound, subscription))
                            .subscribe(subscription::registered, subscription::failed));
                } catch (RuntimeException ex) {
                    subscription.failed(ex);
                }
            }
            return subscription.ready()
                    .doOnSuccess(ignored -> {
                        if (connectionRegistry.ownsUserNotifications(connectionId, subscription)) {
                            outbound.emit(ChatWebSocketEnvelopeDto.reply(commandId,
                                    Map.of("type", "subscribe-user-notifications")));
                        }
                    })
                    .doFinally(signal -> {
                        if (signal == SignalType.CANCEL || signal == SignalType.ON_ERROR) {
                            connectionRegistry.unsubscribeUserNotifications(connectionId, subscription);
                        }
                    });
        }).onErrorResume(ignored -> {
            if (connectionRegistry.get(connectionId).isPresent()) {
                outbound.emit(ChatWebSocketEnvelopeDto.error(commandId, "USER_NOTIFICATIONS_UNAVAILABLE",
                        "用户通知暂不可用，请稍后重试"));
            }
            return Mono.empty();
        });
    }

    private Consumer<UserNotification> notificationConsumer(String connectionId, UserContext user,
            ChatWebSocketOutbound outbound, LocalWebSocketConnectionRegistry.NotificationSubscription subscription) {
        Consumer<UserNotification> send = notification -> {
            if (connectionRegistry.ownsUserNotifications(connectionId, subscription)) {
                outbound.emit(ChatWebSocketEnvelopeDto.notification(notification));
            }
        };
        if (workbenchCardAnswers == null) return send;
        // Serialize card reads per connection off the Redis listener. Overflow falls back to an ID-only refresh.
        Sinks.Many<UserNotification> cards = Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(64));
        subscription.add(cards.asFlux()
                .concatMap(hint -> Mono.fromCallable(() -> resolveCard(user, hint))
                        .subscribeOn(Schedulers.boundedElastic()), 1)
                .subscribe(send,
                        failure -> log.warn("Workbench card push unavailable: {}", failure.getClass().getSimpleName())));
        return hint -> {
            if (!connectionRegistry.ownsUserNotifications(connectionId, subscription)) return;
            if (!WorkbenchCardAnswers.UPDATED.equals(hint.type()) || cards.tryEmitNext(hint).isFailure()) {
                send.accept(hint);
            }
        };
    }

    private UserNotification resolveCard(UserContext user, UserNotification hint) {
        try {
            return workbenchCardAnswers.notification(user, hint);
        } catch (RuntimeException failure) {
            log.warn("Workbench card push requires history refresh: {}", failure.getClass().getSimpleName());
            return hint;
        }
    }

    private Mono<Void> subscribe(String connectionId, UserContext user, ChatWebSocketOutbound outbound,
                                 JsonNode root, String commandId) {
        String topicId = root.path("topicId").asText(null);
        long afterSeq = root.path("afterSeq").asLong(0);
        if (topicId == null || topicId.isBlank()) {
            outbound.emit(ChatWebSocketEnvelopeDto.error(commandId, "BAD_WS_MESSAGE", "topicId 不能为空"));
            return Mono.empty();
        }
        if (workbenchTaskTopics != null && topicId.startsWith("task:")) {
            return workbenchTaskTopics.subscribe(connectionId, user, outbound, root, commandId);
        }
        return Mono.fromCallable(() -> chatStreamService.ensureRunTopicAccessible(user, topicId))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(run -> {
                    if (connectionRegistry.get(connectionId).isEmpty()) {
                        return Mono.empty();
                    }
                    // 连接只持有可取消订阅，不独占等待线程；断连/退订释放监听，不自动 Stop 后台 Run。
                    Sinks.Empty<Void> cancellation = Sinks.empty();
                    try {
                        connectionRegistry.subscribe(connectionId, topicId, run.sessionId(), afterSeq,
                                cancellationDisposable(cancellation));
                    } catch (RuntimeException ex) {
                        cancellation.tryEmitEmpty();
                        return Mono.error(ex);
                    }
                    // 这是订阅受理回复，历史补发尚未完成；afterSeq 表示客户端已消费位置而非服务端最新位置。
                    outbound.emit(ChatWebSocketEnvelopeDto.reply(commandId,
                            Map.of("type", "subscribe", "topicId", topicId, "recovered", afterSeq > 0,
                                    "lastSeq", afterSeq)));
                    AtomicLong lastSeq = new AtomicLong(afterSeq);
                    Disposable heartbeat = startTurnHeartbeat(outbound, topicId, run, lastSeq, cancellation);
                    chatStreamService.resumeRunTopic(user, topicId, afterSeq)
                            .map(eventTranslator::toDto)
                            .takeUntilOther(cancellation.asMono())
                            .doFinally(ignored -> heartbeat.dispose())
                            .subscribe(
                                    dto -> emitTopicEvent(new TopicEventContext(connectionId, outbound, topicId,
                                            run, cancellation, lastSeq), dto),
                                    ex -> handleSubscriptionError(new SubscriptionErrorContext(connectionId,
                                            outbound, topicId, commandId, afterSeq, lastSeq), ex)
                            );
                    return Mono.<Void>empty();
                })
                .onErrorResume(ex -> {
                    outbound.emit(ChatWebSocketEnvelopeDto.error(commandId, "SUBSCRIBE_ERROR", ex.getMessage()));
                    return Mono.<Void>empty();
                });
    }

    private void handleSubscriptionError(SubscriptionErrorContext context, Throwable ex) {
        if (ex instanceof StreamRecoveryRequiredException recovery) {
            long lastSentSeq = context.lastSeq().get();
            long recoveryAfterSeq = Math.max(recovery.afterSeq(), lastSentSeq);
            long actualSeq = recovery.actualSeq() > 0 ? recovery.actualSeq() : recoveryAfterSeq;
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.WEBSOCKET_RECOVERY_FAILED,
                            "WebSocket topic subscription requires Event Resume recovery")
                    .operation("websocket.topic.resume")
                    .attribute("connectionId", context.connectionId())
                    .attribute("topicId", context.topicId())
                    .attribute("recoveryReason", recovery.reason())
                    .attribute("subscribeAfterSeq", context.afterSeq())
                    .attribute("recoveryAfterSeq", recoveryAfterSeq)
                    .attribute("actualSeq", actualSeq)
                    .attribute("lastSentSeq", lastSentSeq)
                    .build(), recovery);
            context.outbound().emit(ChatWebSocketEnvelopeDto.recoverRequired(
                    context.topicId(), recoveryAfterSeq, actualSeq,
                    Map.of(
                            "reason", recovery.reason(),
                            "topicId", context.topicId(),
                            "subscribeAfterSeq", context.afterSeq(),
                            "recoveryAfterSeq", recoveryAfterSeq,
                            "actualSeq", actualSeq,
                            "lastSentSeq", lastSentSeq
                    )));
        } else {
            context.outbound().emit(ChatWebSocketEnvelopeDto.error(
                    context.commandId(), "SUBSCRIBE_ERROR", ex.getMessage()));
        }
        connectionRegistry.unsubscribe(context.connectionId(), context.topicId());
    }

    private Disposable startTurnHeartbeat(ChatWebSocketOutbound outbound, String topicId, ChatRun run,
                                          AtomicLong lastSeq, Sinks.Empty<Void> cancellation) {
        Duration interval = chatStreamProperties.normalizedTurnHeartbeatInterval();
        if (interval.isZero() || interval.isNegative()) {
            return () -> { };
        }
        return reactor.core.publisher.Flux.interval(interval)
                .takeUntilOther(cancellation.asMono())
                .subscribe(
                        ignored -> outbound.emit(ChatWebSocketEnvelopeDto.message(
                                topicId,
                                turnStreamTranslator.heartbeat(run.sessionId(), run.id(), lastSeq.get()),
                                null
                        )),
                        ex -> log.warn(SystemErrorLogEntry.builder(SystemErrorCode.WEBSOCKET_SEND_FAILED,
                                        "WebSocket turn heartbeat send failed")
                                .operation("websocket.heartbeat.send")
                                .attribute("topicId", topicId)
                                .build(), ex)
                );
    }

    private void emitTopicEvent(TopicEventContext context, ChatEventDto dto) {
        if (dto == null) {
            return;
        }
        ChatRun run = context.run();
        if (!run.id().equals(dto.runId()) || !run.sessionId().equals(dto.sessionId())) {
            /*
             * topicId、runId、sessionId 三者必须同时匹配。出现不匹配说明 live source 或 Redis fanout
             * 发生了错误投递；这里直接丢弃，避免跨会话实时消息串到当前连接。
             */
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.WEBSOCKET_SEQUENCE_MISMATCH,
                            "Dropped a WebSocket event whose run or session identity did not match the topic")
                    .runId(run.id())
                    .sessionId(run.sessionId())
                    .operation("websocket.topic.deliver")
                    .attribute("topicId", context.topicId())
                    .attribute("actualRunId", dto.runId())
                    .attribute("actualSessionId", dto.sessionId())
                    .attribute("sequence", dto.sequence())
                    .build());
            return;
        }
        LocalWebSocketConnectionRegistry.DeliveryDecision decision =
                connectionRegistry.markDelivered(context.connectionId(), context.topicId(), dto.sequence());
        if (decision.action() == LocalWebSocketConnectionRegistry.Action.DELIVER) {
            context.lastSeq().set(dto.sequence());
            context.outbound().emit(ChatWebSocketEnvelopeDto.message(
                    context.topicId(),
                    turnStreamTranslator.streamItem(dto),
                    String.valueOf(dto.sequence())
            ));
            if (turnStreamTranslator.isTerminal(dto)) {
                context.outbound().emit(ChatWebSocketEnvelopeDto.message(
                        context.topicId(),
                        turnStreamTranslator.done(dto.sessionId(), dto.runId(), dto.sequence(), dto.type()),
                        null
                ));
                context.cancellation().tryEmitEmpty();
                connectionRegistry.unsubscribe(context.connectionId(), context.topicId());
            }
        } else if (decision.action() == LocalWebSocketConnectionRegistry.Action.RECOVER_REQUIRED) {
            recoverTopic(context, run, decision);
        }
    }

    private void recoverTopic(TopicEventContext context, ChatRun run,
                              LocalWebSocketConnectionRegistry.DeliveryDecision decision) {
        long lastSentSeq = context.lastSeq().get();
        log.warn(SystemErrorLogEntry.builder(SystemErrorCode.WEBSOCKET_SEQUENCE_MISMATCH,
                        "WebSocket event sequence rollback requires recovery")
                .runId(run.id())
                .sessionId(run.sessionId())
                .operation("websocket.topic.deliver")
                .attribute("connectionId", context.connectionId())
                .attribute("topicId", context.topicId())
                .attribute("subscribeAfterSeq", decision.resumeAfterSeq())
                .attribute("recoveryAfterSeq", decision.recoveryAfterSeq())
                .attribute("actualSeq", decision.actualSeq())
                .attribute("highestDeliveredSeq", decision.highestDeliveredSeq())
                .attribute("lastSentSeq", lastSentSeq)
                .build());
        context.outbound().emit(ChatWebSocketEnvelopeDto.recoverRequired(
                context.topicId(), decision.recoveryAfterSeq(), decision.actualSeq(),
                Map.of(
                        "reason", "SEQ_ROLLBACK",
                        "topicId", context.topicId(),
                        "runId", run.id(),
                        "sessionId", run.sessionId(),
                        "subscribeAfterSeq", decision.resumeAfterSeq(),
                        "recoveryAfterSeq", decision.recoveryAfterSeq(),
                        "actualSeq", decision.actualSeq(),
                        "highestDeliveredSeq", decision.highestDeliveredSeq(),
                        "lastSentSeq", lastSentSeq
                )));
        // 发现同 topic seq 回退后暂停该 topic，避免前端恢复期间继续接收更高 seq。
        context.cancellation().tryEmitEmpty();
        connectionRegistry.unsubscribe(context.connectionId(), context.topicId());
    }

    private Disposable cancellationDisposable(Sinks.Empty<Void> cancellation) {
        return new Disposable() {
            private volatile boolean disposed;

            @Override
            public void dispose() {
                disposed = true;
                cancellation.tryEmitEmpty();
            }

            @Override
            public boolean isDisposed() {
                return disposed;
            }
        };
    }

    private String presenceState(JsonNode presenceNode) {
        if (presenceNode == null || presenceNode.isMissingNode() || presenceNode.isNull()) {
            return "foreground";
        }
        if (presenceNode.isObject()) {
            return presenceNode.path("state").asText("foreground");
        }
        String value = presenceNode.asText("foreground");
        return value == null || value.isBlank() ? "foreground" : value;
    }

    private record SubscriptionErrorContext(String connectionId, ChatWebSocketOutbound outbound, String topicId,
                                            String commandId, long afterSeq, AtomicLong lastSeq) {
    }

    private record TopicEventContext(String connectionId, ChatWebSocketOutbound outbound, String topicId,
                                     ChatRun run, Sinks.Empty<Void> cancellation, AtomicLong lastSeq) {
    }
}
