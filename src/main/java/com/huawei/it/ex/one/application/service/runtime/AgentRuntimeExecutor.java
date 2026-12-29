/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.runtime;

import com.huawei.it.ex.one.application.integration.agent.AgentRuntime;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeCancelRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteraction;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.agent.SelectedIntentContext;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.service.observation.TurnTraceCoordinator;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.AttachmentRef;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.ChatRun;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 统一 AgentRuntime 执行器。
 *
 * <p>该类只依赖 AgentRuntime 防腐层接口，不关心底层实现是 Relay、HTTP、gRPC 还是其他企业内部
 * Runtime。普通问答通过 {@link AgentRuntime}，协议级澄清/审批续接通过
 * {@link AgentRuntimeInteraction}；两者分开可以避免把可选交互能力塞进 Runtime 主接口。当前上线版本
 * 通过 registry 按 provider 装配 Relay 或 DomainAgent Runtime；没有命中 DomainAgent 绑定或路由的请求会进入当前 AgentRuntime，
 * 并通过 RuntimeBinding 保持多轮会话。</p>
 */
@Service
public class AgentRuntimeExecutor {

    private TurnTraceCoordinator turns = TurnTraceCoordinator.DISABLED;
    private ChatFlowHookPublisher flowHooks = ChatFlowHookPublisher.NOOP;

    @Autowired(required = false)
    void setFlowHooks(ChatFlowHookPublisher publisher) { this.flowHooks = publisher; }

    @Autowired(required = false)
    void setObservationSupport(TurnTraceCoordinator value) { this.turns = value; }

    private static final String DOMAIN_AGENT_PROVIDER = "domain-agent";

    private final AgentRuntimeRegistry runtimeRegistry;
    private final WorkloadConcurrencyLimiter concurrencyLimiter;

    public AgentRuntimeExecutor(AgentRuntime runtime, WorkloadConcurrencyLimiter concurrencyLimiter) {
        this(new AgentRuntimeRegistry(runtime == null ? List.of() : List.of(runtime),
                        runtime == null ? "relay" : runtime.provider()),
                concurrencyLimiter);
    }

    public AgentRuntimeExecutor(AgentRuntime runtime, AgentRuntimeInteraction runtimeInteraction,
                                WorkloadConcurrencyLimiter concurrencyLimiter) {
        this(runtimeInteraction == null ? runtime : new RuntimeWithInteraction(runtime, runtimeInteraction),
                concurrencyLimiter);
    }

    @Autowired
    public AgentRuntimeExecutor(AgentRuntimeRegistry runtimeRegistry, WorkloadConcurrencyLimiter concurrencyLimiter) {
        this.runtimeRegistry = runtimeRegistry;
        this.concurrencyLimiter = concurrencyLimiter;
    }

    public Flux<ChatEvent> execute(RuntimeExecutionContext context) {
        var command = context.command();
        var user = context.user();
        var binding = context.binding();
        List<AttachmentRef> attachments = command.attachments() == null ? List.of() : command.attachments();
        // AgentRuntimeRequest 不再携带旧能力列表。复杂 Agent 需要的外部能力编排应由 Runtime 自己管理，
        // SuperAgent 只传当前用户消息、可见上下文快照、意图/路由信号和上次 runtimeSessionId。
        // forwardHeaders 仅为运行期内存快照，可信 Runtime adapter 决定是否放入出站请求头。
        AgentRuntimeRequest request = new AgentRuntimeRequest(
                user.tenantId(),
                user.ownerUserId(),
                user.userAccount(),
                user.globalUserId(),
                command.sessionId(),
                context.runId(),
                binding == null ? null : binding.runtimeSessionId(),
                context.runtimeSessionMode(),
                command.message(),
                attachments,
                context.documents(),
                context.memory(),
                context.intent(),
                context.route(),
                SelectedIntentContext.removeReserved(command.metadata()),
                binding == null ? Map.of() : binding.metadata(),
                context.forwardHeaders(),
                context.traceContext(),
                context.userMessageId()
        );
        AgentRuntime runtime = context.binding() == null
                ? runtimeRegistry.defaultRuntime()
                : runtimeRegistry.runtime(context.binding().provider());
        String provider = runtime.provider();
        var traced = request.withTurnTraceContext(turns.context(context.runId()));
        return protect(provider, runtime.query(traced), () -> flowHooks.beforeSkillInvoke(provider, traced));
    }

    public Flux<ChatEvent> continueWithUserResponse(RuntimeInteractionResponseContext context) {
        var request = new AgentRuntimeInteractionResponseRequest(
                context.user().tenantId(),
                context.user().ownerUserId(),
                context.user().userAccount(),
                context.user().globalUserId(),
                context.sessionId(),
                context.runId(),
                context.runtimeSessionId(),
                context.runtimeProvider(),
                context.interactionId(),
                context.interactionType(),
                context.approvalId(),
                context.responsePayload(),
                context.forwardHeaders(),
                context.traceContext(),
                context.runtimeMetadata(),
                context.dispatchState()
        );
        var traced = request.withTurnTraceContext(turns.context(context.runId()));
        return protect(context.runtimeProvider(), runtimeRegistry.continueWithUserResponse(traced),
                () -> flowHooks.beforeSkillInvoke(traced, context.routeSource(), context.userMessageId()));
    }

    public boolean supportsWaitingUserResponse(String runtimeProvider) {
        return runtimeRegistry.supportsWaitingUserResponse(runtimeProvider);
    }

    /**
     * 尽力取消当前 Runtime run。
     */
    public Mono<Void> cancel(ChatRun run, UserContext user, RuntimeForwardHeaders forwardHeaders) {
        return cancel(run, user, TraceContext.empty(), forwardHeaders);
    }

    public Mono<Void> cancel(ChatRun run, UserContext user,
                             TraceContext traceContext,
                             RuntimeForwardHeaders forwardHeaders) {
        if (run == null) {
            return Mono.empty();
        }
        Map<String, Object> cancelMetadata = new java.util.LinkedHashMap<>();
        cancelMetadata.put("routeType", run.routeType() == null ? "" : run.routeType());
        cancelMetadata.putAll(com.huawei.it.ex.one.domain.runtime.RuntimeProfileMetadata.copyRunMetadata(
                run.metadata()));
        AgentRuntimeCancelRequest request = new AgentRuntimeCancelRequest(
                user.tenantId(),
                user.ownerUserId(),
                run.sessionId(),
                run.id(),
                run.runtimeSessionId(),
                run.runtimeProvider(),
                run.agentCode(),
                run.cancelReason(),
                Map.copyOf(cancelMetadata),
                forwardHeaders,
                traceContext
        );
        return cancel(request.withTurnTraceContext(turns.restore(run, true)));
    }

    /**
     * 使用已完成归属校验的取消请求调用指定 Runtime。
     *
     * <p>该入口供历史 {@code WAITING_USER} run 使用；它可能需要通过 Interaction 中保存的
     * runtimeSessionId 恢复 Relay 临时连接，而不能伪造或改写历史 ChatRun。</p>
     */
    public Mono<Void> cancel(AgentRuntimeCancelRequest request) {
        if (request == null || request.provider() == null || request.provider().isBlank()) {
            return Mono.empty();
        }
        return runtimeRegistry.runtime(request.provider()).cancel(request.turnTraceContext() == null
                ? request.withTurnTraceContext(turns.context(request.runId())) : request);
    }

    private Flux<ChatEvent> protect(String provider, Flux<ChatEvent> source, Runnable beforeInvoke) {
        // defer 必须在并发保护内侧：未订阅或未获得许可时不采集，Runtime 内部重试不重复采集。
        Flux<ChatEvent> invocation = flowHooks == ChatFlowHookPublisher.NOOP ? source : Flux.defer(() -> {
            beforeInvoke.run();
            return source;
        });
        return DOMAIN_AGENT_PROVIDER.equalsIgnoreCase(provider)
                ? concurrencyLimiter.protectDomainAgent(invocation)
                : concurrencyLimiter.protectAgentRuntime(invocation);
    }

    private record RuntimeWithInteraction(AgentRuntime runtime, AgentRuntimeInteraction interaction)
            implements AgentRuntime, AgentRuntimeInteraction {
        @Override
        public String provider() {
            return runtime == null ? "relay" : runtime.provider();
        }

        @Override
        public Flux<ChatEvent> query(AgentRuntimeRequest request) {
            return runtime == null ? Flux.empty() : runtime.query(request);
        }

        @Override
        public Mono<Void> cancel(AgentRuntimeCancelRequest request) {
            return runtime == null ? Mono.empty() : runtime.cancel(request);
        }

        @Override
        public Flux<ChatEvent> continueWithUserResponse(AgentRuntimeInteractionResponseRequest request) {
            return interaction.continueWithUserResponse(request);
        }

        @Override
        public boolean supportsWaitingUserResponse(String runtimeProvider) {
            return interaction.supportsWaitingUserResponse(runtimeProvider);
        }
    }
}
