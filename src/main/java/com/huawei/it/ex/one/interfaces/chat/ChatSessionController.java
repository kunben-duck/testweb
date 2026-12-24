/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import com.huawei.it.ex.one.application.facade.ChatSessionFacade;
import com.huawei.it.ex.one.application.facade.ChatSessionFirstAssistantSummary;
import com.huawei.it.ex.one.application.integration.conversation.ChatSessionLastRunSummary;
import com.huawei.it.ex.one.application.integration.conversation.SessionAppScope;
import com.huawei.it.ex.one.application.integration.conversation.SessionListFilter;
import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.application.service.chat.ChatFeedbackApplicationService;
import com.huawei.it.ex.one.application.service.chat.ChatRunApplicationService;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchCardAnswers;
import com.huawei.it.ex.one.common.error.SystemErrorCode;
import com.huawei.it.ex.one.common.error.SystemErrorLogEntry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatMessageAttachment;
import com.huawei.it.ex.one.domain.chat.ChatMessageFeedback;
import com.huawei.it.ex.one.domain.chat.ChatMessagePage;
import com.huawei.it.ex.one.domain.chat.ChatMessagePart;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.ChatSessionNumberPage;
import com.huawei.it.ex.one.domain.chat.ChatSessionPage;
import com.huawei.it.ex.one.domain.chat.ChatStreamTopics;
import com.huawei.it.ex.one.interfaces.chat.dto.BatchDeleteChatSessionsDto;
import com.huawei.it.ex.one.interfaces.chat.dto.BatchDeleteChatSessionsRequest;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatMessageAttachmentDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatMessageDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatMessagePageDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatMessagePartDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatMessageTreeDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatMessageTreeNodeDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatMessageVersionInfoDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatSessionAppDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatSessionAppListDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatSessionDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatSessionNumberPageDto;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatSessionPageDto;
import com.huawei.it.ex.one.interfaces.chat.dto.CreateChatBranchRequest;
import com.huawei.it.ex.one.interfaces.chat.dto.CreateChatSessionRequest;
import com.huawei.it.ex.one.interfaces.chat.dto.MarkChatSessionReadRequest;
import com.huawei.it.ex.one.interfaces.chat.dto.MessageFeedbackDto;
import com.huawei.it.ex.one.interfaces.chat.dto.SelectChatPathRequest;
import com.huawei.it.ex.one.interfaces.chat.dto.UpdateChatSessionRequest;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 聊天会话管理接口。
 *
 * <p>第一版提供创建、查询、列表、归档、恢复和删除能力；会话归属由 application 层通过当前 UserContext 校验。</p>
 */
@RestController
@RequestMapping("/v1/chat/sessions")
@Validated
public class ChatSessionController {
    private static final AppLogger log = AppLoggerFactory.getLogger(ChatSessionController.class);
    private static final String ASSISTANT_ROLE = "assistant";

    private final ChatSessionFacade facade;
    private final ChatFeedbackApplicationService feedbackService;
    private final ChatRunApplicationService chatRunService;
    private final AuthContextProvider auth;
    private final PermissionChecker permissionChecker;
    private final ChatMessageVersionViewAssembler versionViewAssembler;
    private final IntentFeedbackViewAssembler intentFeedbackViewAssembler;
    private final HistoryMobileCardViewAssembler historyMobileCardViewAssembler;
    private WorkbenchCardAnswers workbenchCardAnswers;

    @Autowired(required = false)
    void setWorkbenchCardAnswers(WorkbenchCardAnswers workbenchCardAnswers) {
        this.workbenchCardAnswers = workbenchCardAnswers;
    }

    @Autowired
    public ChatSessionController(ChatSessionFacade facade, ChatFeedbackApplicationService feedbackService,
                                 ChatRunApplicationService chatRunService, AuthContextProvider auth,
                                 PermissionChecker permissionChecker, ChatMessageVersionViewAssembler versionViewAssembler,
                                 IntentFeedbackViewAssembler intentFeedbackViewAssembler,
                                 HistoryMobileCardViewAssembler historyMobileCardViewAssembler) {
        this.facade = facade;
        this.feedbackService = feedbackService;
        this.chatRunService = chatRunService;
        this.auth = auth;
        this.permissionChecker = permissionChecker;
        this.versionViewAssembler = versionViewAssembler;
        this.intentFeedbackViewAssembler = intentFeedbackViewAssembler;
        this.historyMobileCardViewAssembler = historyMobileCardViewAssembler;
    }

    public ChatSessionController(ChatSessionFacade facade, ChatFeedbackApplicationService feedbackService,
                                 ChatRunApplicationService chatRunService, AuthContextProvider auth,
                                 PermissionChecker permissionChecker, ChatMessageVersionViewAssembler versionViewAssembler,
                                 IntentFeedbackViewAssembler intentFeedbackViewAssembler) {
        this(facade, feedbackService, chatRunService, auth, permissionChecker, versionViewAssembler,
                intentFeedbackViewAssembler, null);
    }

    public ChatSessionController(ChatSessionFacade facade, ChatFeedbackApplicationService feedbackService,
                                 ChatRunApplicationService chatRunService,
                                 AuthContextProvider auth,
                                 PermissionChecker permissionChecker,
                                 ChatMessageVersionViewAssembler versionViewAssembler) {
        this(facade, feedbackService, chatRunService, auth, permissionChecker, versionViewAssembler, null);
    }

    /**
     * 创建当前用户的新聊天会话。
     *
     * @param request 会话创建请求；为空时使用默认标题和 web 渠道。
     * @return 新建会话元数据。
     */
    @PostMapping
    public Mono<ChatSessionDto> create(@Valid @RequestBody(required = false) CreateChatSessionRequest request) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> {
                    String title = request == null ? null : request.title();
                    String channel = request == null ? null : request.channel();
                    String appId = request == null ? null : request.appId();
                    String appName = request == null ? null : request.appName();
                    return toDto(facade.createSession(user, title, channel, appId, appName));
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查询当前用户非删除会话中的全部应用分类。
     *
     * @param channel 可选会话来源渠道精确过滤条件。
     * @return 按最近会话活动时间倒序排列的应用分类。
     */
    @GetMapping("/apps")
    public Mono<ChatSessionAppListDto> apps(
            @Size(max = 64, message = "channel 长度不能超过 64")
            @RequestParam(value = "channel", required = false) String channel) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> new ChatSessionAppListDto(
                        facade.listSessionApps(user, channel).stream()
                                .map(app -> new ChatSessionAppDto(app.appId(), app.appName()))
                                .toList()))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 分页查询当前用户会话列表。
     *
     * @param appId 可选应用标识精确过滤条件。
     * @param appScope 可选 App 范围；MAIN_SITE 表示仅查询未绑定 appId 的主站会话。
     * @param title 可选会话标题包含过滤条件。
     * @param keyword 可选标题、user问题及assistant回答统一包含过滤条件；与title互斥。
     * @param channel 可选会话来源渠道精确过滤条件。
     * @param cursor 上一页返回的游标；为空时查询第一页。
     * @param limit 最大返回条数，应用层会做上限保护。
     * @return 会话分页结果，按最近更新时间倒序排列。
     */
    @GetMapping
    public Mono<ChatSessionPageDto> list(
            @Size(max = 128, message = "appId 长度不能超过 128")
            @RequestParam(value = "appId", required = false) String appId,
            @RequestParam(value = "appScope", required = false) SessionAppScope appScope,
            @Size(max = 256, message = "title 长度不能超过 256")
            @RequestParam(value = "title", required = false) String title,
            @RequestParam(value = "keyword", required = false) String keyword,
            @Size(max = 64, message = "channel 长度不能超过 64")
            @RequestParam(value = "channel", required = false) String channel,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> {
                    ChatSessionPage page = facade.listSessions(
                            user, new SessionListFilter(appId, title, channel, appScope, keyword), cursor, limit);
                    Map<String, ChatSessionFirstAssistantSummary> firstAssistantSummaries =
                            facade.findFirstAssistantSummaries(user, page.items());
                    Map<String, ChatSessionLastRunSummary> lastRunBriefs = lastRunBriefs(user, page.items());
                    return new ChatSessionPageDto(
                            page.items().stream()
                                    .map(session -> toDto(session, firstAssistantSummaries.get(session.id()),
                                            lastRunBriefs == null ? null : lastRunBriefs.get(session.id())))
                                    .toList(),
                            page.nextCursor()
                    );
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 按页码分页查询当前用户历史会话列表。
     *
     * <p>该接口用于需要 {@code curPage/pageSize/totalRows} 的传统分页 UI；现有 cursor 分页接口
     * 保持不变。返回项会批量装配首条 assistant 完整回答，避免列表页逐会话查询历史消息。</p>
     *
     * @param appId 可选应用标识精确过滤条件。
     * @param appScope 可选 App 范围；MAIN_SITE 表示仅查询未绑定 appId 的主站会话。
     * @param title 已废弃的标题过滤参数；非空时提示调用方改用 keyword。
     * @param keyword 可选标题、user问题及assistant回答统一包含过滤条件。
     * @param channel 可选会话来源渠道精确过滤条件。
     * @param curPage 当前页码，从 1 开始；非法值由应用层归一化。
     * @param pageSize 每页条数；应用层会限制最大值。
     * @return 会话页码分页结果。
     */
    @GetMapping("/page")
    public Mono<ChatSessionNumberPageDto> listByPage(
            @Size(max = 128, message = "appId 长度不能超过 128")
            @RequestParam(value = "appId", required = false) String appId,
            @RequestParam(value = "appScope", required = false) SessionAppScope appScope,
            @RequestParam(value = "title", required = false) String title,
            @RequestParam(value = "keyword", required = false) String keyword,
            @Size(max = 64, message = "channel 长度不能超过 64")
            @RequestParam(value = "channel", required = false) String channel,
            @RequestParam(value = "curPage", defaultValue = "1") int curPage,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize) {
        if (title != null && !title.isBlank()) {
            throw new IllegalArgumentException("会话页码查询已不支持 title，请改用 keyword");
        }
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> {
                    ChatSessionNumberPage page = facade.listSessionsByPage(
                            user, SessionListFilter.forPage(appId, keyword, channel, appScope), curPage, pageSize);
                    Map<String, ChatSessionFirstAssistantSummary> firstAssistantSummaries =
                            facade.findFirstAssistantSummaries(user, page.items());
                    Map<String, ChatSessionLastRunSummary> lastRunSummaries =
                            lastRunSummaries(user, page.items());
                    return new ChatSessionNumberPageDto(
                            page.items().stream()
                                    .map(session -> {
                                        ChatSessionLastRunSummary summary = lastRunSummaries == null
                                                ? null : lastRunSummaries.get(session.id());
                                        return toDto(session, firstAssistantSummaries.get(session.id()),
                                                summary);
                                    })
                                    .toList(),
                            page.curPage(),
                            page.pageSize(),
                            page.totalRows(),
                            page.totalPages()
                    );
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查询当前用户可见的单个会话。
     *
     * @param sessionId 会话标识；服务端会校验会话归属。
     * @return 会话元数据。
     */
    @GetMapping("/{sessionId}")
    public Mono<ChatSessionDto> get(@PathVariable("sessionId") String sessionId) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(facade.getSession(user, sessionId)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 将会话已读水位推进到前端已经实际展示的消息 sequence。
     */
    @PostMapping("/{sessionId}/read")
    public Mono<ChatSessionDto> markRead(@PathVariable("sessionId") String sessionId,
                                         @Valid @RequestBody MarkChatSessionReadRequest request) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(
                        facade.markSessionRead(user, sessionId, request.readThroughSeq())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查询所选会话的历史消息。
     *
     * <p>返回值按创建时间正序排列，适合前端切换会话后直接渲染历史气泡。
     * 正在输出中的增量内容仍通过 WebSocket 或 Event Resume。</p>
     *
     * @param sessionId 会话标识；服务端会校验会话归属。
     * @param cursor 上一页返回的游标；为空时查询最近一页。
     * @param limit 最大返回条数，应用层会做上限保护。
     * @return 历史消息分页结果。
     */
    @GetMapping("/{sessionId}/messages")
    public Mono<ChatMessagePageDto> messages(@PathVariable("sessionId") String sessionId,
                                                  @RequestParam(value = "leafMessageId", required = false) String leafMessageId,
                                                  @RequestParam(value = "cursor", required = false) String cursor,
                                                  @RequestParam(value = "limit", defaultValue = "50") int limit) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> readMessagePage(user, sessionId,
                        facade.listMessages(user, sessionId, leafMessageId, cursor, limit), true))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 运营跨归属历史分页。Jalor 必须单独授权此路径并阻断绕过网关的访问；
     * 通用 PermissionChecker 不提供运营权限校验。
     */
    @GetMapping("/{sessionId}/messages/operations")
    public Mono<ChatMessagePageDto> operationsMessages(@PathVariable("sessionId") String sessionId,
                                                      @RequestParam(value = "leafMessageId", required = false) String leafMessageId,
                                                      @RequestParam(value = "cursor", required = false) String cursor,
                                                      @RequestParam(value = "limit", defaultValue = "50") int limit) {
        UserContext operator = resolveChatUser();
        return Mono.fromCallable(() -> {
                    ChatSession session = facade.getSessionForOperations(operator, sessionId);
                    // 仅用于本次历史读取的归属上下文，不写入认证上下文或用于任何写操作。
                    UserContext owner = new UserContext(session.tenantId(), session.userId(), session.userId());
                    log.info("Operations message history access: operatorTenantId={} operatorUserId={} "
                                    + "targetTenantId={} targetUserId={} sessionId={}",
                            operator.tenantId(), operator.ownerUserId(),
                            session.tenantId(), session.userId(), session.id());
                    // 运营读取使用的是代查归属，不授予操作者该用户的私人表单权限。
                    return readMessagePage(owner, session.id(),
                            facade.listMessages(owner, session.id(), leafMessageId, cursor, limit), false);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private ChatMessagePageDto readMessagePage(
            UserContext user, String sessionId, ChatMessagePage page, boolean personal) {
        Map<String, ChatMessageVersionInfoDto> versionInfos = page.items().isEmpty()
                ? Map.of()
                : versionViewAssembler.assemblePage(
                        page.items(),
                        facade.listMessageVersionCandidates(
                                user,
                                sessionId,
                                page.items().stream().map(ChatMessage::id).toList()));
        var items = personal ? withCardAnswers(user, sessionId, page.items()) : page.items();
        return new ChatMessagePageDto(toMessageDtos(user, sessionId, items, versionInfos), page.nextCursor());
    }

    /**
     * 查询当前会话完整可见消息树。
     *
     * <p>该接口返回 mapping/current leaf 结构，但只返回 user/assistant 业务可见消息；
     * hidden system 和下游工具原始节点不会暴露给前端。</p>
     *
     * @param sessionId 会话标识；服务端会校验会话归属且排除已删除会话。
     * @return 当前会话完整消息树。
     */
    @GetMapping("/{sessionId}/messages/tree")
    public Mono<ChatMessageTreeDto> messageTree(@PathVariable("sessionId") String sessionId) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> {
                    ChatSession session = facade.getSession(user, sessionId);
                    List<ChatMessage> messages = facade.listMessageTree(user, sessionId);
                    return toMessageTreeDto(user, session, messages);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查询某条消息在同一父节点下的候选版本。
     *
     * @param sessionId 会话标识；服务端会校验会话归属。
     * @param messageId 消息标识；服务端会校验消息属于该会话。
     * @return 同父节点、同角色的候选消息列表，按 siblingIndex 排列。
     */
    @GetMapping("/{sessionId}/messages/{messageId}/variants")
    public Mono<List<ChatMessageDto>> variants(@PathVariable("sessionId") String sessionId,
                                               @PathVariable("messageId") String messageId) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toMessageDtos(user, sessionId, facade.listVariants(user, sessionId, messageId)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 切换会话当前 active path。
     *
     * <p>该接口只改变会话当前叶子，不会创建新 run，也不会触发 Runtime/DomainAgent 调用。</p>
     *
     * @param sessionId 会话标识；服务端会校验会话归属。
     * @param request 目标叶子消息请求。
     * @return 切换后的会话元数据。
     */
    @PostMapping("/{sessionId}/path")
    public Mono<ChatSessionDto> selectPath(@PathVariable("sessionId") String sessionId,
                                           @RequestBody SelectChatPathRequest request) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(facade.selectPath(user, sessionId,
                        request == null ? null : request.leafMessageId())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 从会话中的某条消息创建只读历史快照分支。
     *
     * <p>服务端会复制 root 到来源消息的可见路径，并把复制出的历史消息标记为 locked。
     * 新分支后续新增消息仍然是普通 NORMAL 消息，可以继续编辑或重新生成。</p>
     *
     * @param sessionId 来源会话标识。
     * @param request 分支来源消息与可选标题。
     * @return 新建分支会话元数据。
     */
    @PostMapping("/{sessionId}/branches")
    public Mono<ChatSessionDto> createBranch(@PathVariable("sessionId") String sessionId,
                                             @RequestBody CreateChatBranchRequest request) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(facade.createBranch(user, sessionId,
                        request == null ? null : request.sourceMessageId(),
                        request == null ? null : request.title())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 重命名当前用户会话。
     *
     * <p>推荐使用 POST；PATCH 保留旧客户端兼容，两个方法共用相同的权限及事务逻辑。</p>
     *
     * @param sessionId 会话标识；服务端会校验会话归属。
     * @param request 更新请求；title 为空时保留原标题。
     * @return 更新后的会话元数据。
     */
    @RequestMapping(value = "/{sessionId}", method = {RequestMethod.POST, RequestMethod.PATCH})
    public Mono<ChatSessionDto> update(@PathVariable("sessionId") String sessionId,
                                            @RequestBody(required = false) UpdateChatSessionRequest request) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(facade.renameSession(user, sessionId, request == null ? null : request.title())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 将当前用户的应用会话转为主站会话，不改变会话状态或历史。
     *
     * @param sessionId 会话标识；服务端校验归属，重复转换幂等。
     * @return 清空应用标签后的会话元数据。
     */
    @PostMapping("/{sessionId}/promote")
    public Mono<ChatSessionDto> promote(@PathVariable("sessionId") String sessionId) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(facade.promoteSession(user, sessionId)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 归档当前用户会话。
     *
     * @param sessionId 会话标识；服务端会校验会话归属。
     * @return 归档后的会话元数据。
     */
    @PostMapping("/{sessionId}/archive")
    public Mono<ChatSessionDto> archive(@PathVariable("sessionId") String sessionId) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(facade.archiveSession(user, sessionId)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 恢复当前用户归档会话。
     *
     * @param sessionId 会话标识；服务端会校验会话归属。
     * @return 恢复后的会话元数据。
     */
    @PostMapping("/{sessionId}/restore")
    public Mono<ChatSessionDto> restore(@PathVariable("sessionId") String sessionId) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(facade.restoreSession(user, sessionId)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 软删除当前用户会话。
     *
     * <p>该接口只把会话状态置为 DELETED，不物理删除消息、run、event、反馈或附件引用。
     * 若会话仍有 active run，应用层会先主动取消本轮 run，再删除会话。</p>
     *
     * @param sessionId 会话标识；服务端会校验会话归属。
     * @return 删除后的会话元数据。
     */
    @DeleteMapping("/{sessionId}")
    public Mono<ChatSessionDto> delete(@PathVariable("sessionId") String sessionId) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> toDto(facade.deleteSession(user, sessionId)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 批量软删除当前用户会话。
     *
     * <p>删除采用 all-or-nothing 语义：只要任意会话不存在或不属于当前用户，
     * 本次批量请求整体失败，不做部分删除；运行中的会话会由应用层先主动取消 run。</p>
     *
     * @param request 批量删除请求，包含待删除 sessionIds。
     * @return 删除后的会话快照列表。
     */
    @DeleteMapping
    public Mono<BatchDeleteChatSessionsDto> deleteBatch(@RequestBody(required = false) BatchDeleteChatSessionsRequest request) {
        UserContext user = resolveChatUser();
        return Mono.fromCallable(() -> {
                    List<ChatSession> deleted = facade.deleteSessions(user, request == null ? null : request.sessionIds());
                    List<ChatSessionDto> items = deleted.stream().map(this::toDto).toList();
                    return new BatchDeleteChatSessionsDto(items.size(), items);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private UserContext resolveChatUser() {
        UserContext user = auth.resolve();
        permissionChecker.checkChatPermission(user);
        return user;
    }

    private ChatSessionDto toDto(ChatSession session) {
        return toDto(session, null, null);
    }

    private ChatSessionDto toDto(ChatSession session, ChatSessionFirstAssistantSummary firstAssistant,
                                 ChatSessionLastRunSummary lastRun) {
        ChatRunStatus lastRunStatus = lastRun == null ? null : lastRun.status();
        // ID与状态来自同一条批量查询结果，不能再按会话查询以免混入下一轮Run。
        String activeRunId = lastRunStatus == ChatRunStatus.RUNNING || lastRunStatus == ChatRunStatus.CANCELLING
                ? lastRun.runId() : null;
        if (activeRunId != null && activeRunId.isBlank()) {
            activeRunId = null;
        }
        return new ChatSessionDto(
                session.id(),
                session.tenantId(),
                session.userId(),
                session.title(),
                session.status(),
                lastRunStatus == null ? null : lastRunStatus.name(),
                lastRun == null ? null : lastRun.skillId(),
                session.channel(),
                session.appId(),
                session.appName(),
                session.currentLeafMessageId(),
                session.rootSessionId(),
                session.branchSourceSessionId(),
                session.branchSourceMessageId(),
                session.hasUnread(),
                session.latestMessageSeq(),
                session.lastReadSeq(),
                firstAssistant == null ? null : firstAssistant.content(),
                firstAssistant == null ? null : firstAssistant.metadataJson(),
                session.createdAt(),
                session.updatedAt(),
                activeRunId,
                activeRunId == null ? null : ChatStreamTopics.runTopic(activeRunId)
        );
    }

    private Map<String, ChatSessionLastRunSummary> lastRunBriefs(UserContext user, List<ChatSession> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return Map.of();
        }
        List<String> sessionIds = sessions.stream()
                .map(ChatSession::id)
                .toList();
        try {
            return chatRunService.findLastRunBriefs(user, sessionIds);
        } catch (RuntimeException ex) {
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.DATABASE_READ_FAILED,
                            "Last run status batch lookup failed; returning session list without run status")
                    .operation("chat-session.last-run-status.batch-read")
                    .attribute("sessionCount", sessionIds.size())
                    .build(), ex);
            return null;
        }
    }

    private Map<String, ChatSessionLastRunSummary> lastRunSummaries(
            UserContext user, List<ChatSession> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return Map.of();
        }
        List<String> sessionIds = sessions.stream()
                .map(ChatSession::id)
                .toList();
        try {
            return chatRunService.findLastRunSummaries(user, sessionIds);
        } catch (RuntimeException ex) {
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.DATABASE_READ_FAILED,
                            "Last run summary batch lookup failed; returning session list without run summary")
                    .operation("chat-session.last-run-summary.batch-read")
                    .attribute("sessionCount", sessionIds.size())
                    .build(), ex);
            return null;
        }
    }

    private ChatMessageDto toMessageDto(ChatMessage message, ChatMessageFeedback feedback,
                                        String assistantSource,
                                        ChatMessageVersionInfoDto versionInfo) {
        String resolvedAssistantSource = ASSISTANT_ROLE.equals(message.role()) ? assistantSource : null;
        return new ChatMessageDto(
                message.id(),
                message.sessionId(),
                message.parentMessageId(),
                message.nodeOrder(),
                message.treeDepth(),
                message.siblingIndex(),
                message.role(),
                message.content(),
                message.tokenCount(),
                message.runId(),
                resolvedAssistantSource,
                message.originType(),
                message.locked(),
                message.sourceSessionId(),
                message.sourceMessageId(),
                message.editedFromMessageId(),
                message.regeneratedFromMessageId(),
                message.metadataJson(),
                toPartDtos(message),
                toAttachmentDtos(message.attachments()),
                feedback == null ? null : toFeedbackDto(feedback),
                versionInfo,
                message.createdAt(), null, message.channel()
        );
    }

    private List<ChatMessagePartDto> toPartDtos(ChatMessage message) {
        List<ChatMessagePart> parts = message.parts();
        if (parts == null || parts.isEmpty()) {
            return List.of();
        }
        List<ChatMessagePartDto> views = parts.stream()
                .map(part -> new ChatMessagePartDto(
                        part.id(),
                        part.messageId(),
                        part.runId(),
                        part.partType(),
                        part.sourceType(),
                        part.contentText(),
                        part.title(),
                        part.status(),
                        part.channel(),
                        part.displayHint(),
                        part.visible(),
                        part.payload(),
                        part.partOrder(),
                        part.createdAt()
                ))
                .toList();
        return historyMobileCardViewAssembler == null ? views : historyMobileCardViewAssembler.enrich(message, views);
    }

    private List<ChatMessageAttachmentDto> toAttachmentDtos(List<ChatMessageAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return List.of();
        }
        return attachments.stream()
                .map(attachment -> new ChatMessageAttachmentDto(
                        attachment.id(),
                        attachment.documentId(),
                        attachment.attachmentOrder(),
                        attachment.name(),
                        attachment.contentType(),
                        attachment.sizeBytes(),
                        attachment.sourceAttachmentId(),
                        attachment.createdAt()
                ))
                .toList();
    }

    private List<ChatMessage> withCardAnswers(UserContext user, String sessionId, List<ChatMessage> messages) {
        return workbenchCardAnswers == null ? messages : workbenchCardAnswers.enrich(user, sessionId, messages);
    }

    private ChatMessageTreeDto toMessageTreeDto(UserContext user, ChatSession session, List<ChatMessage> messages) {
        List<ChatMessage> orderedMessages = messages == null ? List.of() : withCardAnswers(user, session.id(), messages).stream()
                .sorted(Comparator.comparing(ChatMessage::nodeOrder).thenComparing(ChatMessage::createdAt))
                .toList();
        Set<String> messageIds = orderedMessages.stream().map(ChatMessage::id).collect(Collectors.toSet());
        Map<String, ChatMessageFeedback> feedbacks = feedbackService.findActiveByMessages(user, session.id(), orderedMessages);
        Map<String, ChatMessageVersionInfoDto> versionInfos =
                versionViewAssembler.assemble(orderedMessages, orderedMessages);
        Map<String, String> assistantSources = assistantSources(user, orderedMessages);
        Map<String, ChatMessageDto> views = enrichIntentFeedback(user, session.id(), orderedMessages.stream()
                .map(message -> toMessageDto(message, feedbacks.get(message.id()),
                        message.runId() == null ? null : assistantSources.get(message.runId()),
                        versionInfos.get(message.id()))).toList()).stream()
                .collect(Collectors.toMap(ChatMessageDto::messageId, message -> message));
        Map<String, List<String>> childrenByParent = orderedMessages.stream()
                .filter(message -> message.parentMessageId() != null && messageIds.contains(message.parentMessageId()))
                .collect(Collectors.groupingBy(ChatMessage::parentMessageId, LinkedHashMap::new,
                        Collectors.mapping(ChatMessage::id, Collectors.toList())));
        Map<String, ChatMessageTreeNodeDto> mapping = new LinkedHashMap<>();
        for (ChatMessage message : orderedMessages) {
            mapping.put(message.id(), new ChatMessageTreeNodeDto(
                    message.id(),
                    views.get(message.id()),
                    message.parentMessageId(),
                    childrenByParent.getOrDefault(message.id(), List.of())
            ));
        }
        List<String> rootMessageIds = orderedMessages.stream()
                .filter(message -> message.parentMessageId() == null || !messageIds.contains(message.parentMessageId()))
                .map(ChatMessage::id)
                .toList();
        return new ChatMessageTreeDto(session.id(), session.currentLeafMessageId(), rootMessageIds, mapping);
    }

    private List<ChatMessageDto> toMessageDtos(UserContext user, String sessionId, List<ChatMessage> messages) {
        return toMessageDtos(user, sessionId, withCardAnswers(user, sessionId, messages), Map.of());
    }

    private List<ChatMessageDto> toMessageDtos(UserContext user, String sessionId, List<ChatMessage> messages,
                                               Map<String, ChatMessageVersionInfoDto> versionInfos) {
        Map<String, ChatMessageFeedback> feedbacks = feedbackService.findActiveByMessages(user, sessionId, messages);
        Map<String, String> assistantSources = assistantSources(user, messages);
        return enrichIntentFeedback(user, sessionId, messages.stream()
                .map(message -> toMessageDto(message, feedbacks.get(message.id()),
                        message.runId() == null ? null : assistantSources.get(message.runId()),
                        versionInfos.get(message.id())))
                .toList());
    }

    private List<ChatMessageDto> enrichIntentFeedback(
            UserContext user, String sessionId, List<ChatMessageDto> messages) {
        return intentFeedbackViewAssembler == null ? messages
                : intentFeedbackViewAssembler.enrich(user, sessionId, messages);
    }

    private Map<String, String> assistantSources(UserContext user, List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return Map.of();
        }
        List<String> runIds = messages.stream()
                .filter(message -> ASSISTANT_ROLE.equals(message.role()))
                .map(ChatMessage::runId)
                .filter(runId -> runId != null && !runId.isBlank())
                .distinct()
                .toList();
        if (runIds.isEmpty()) {
            return Map.of();
        }
        try {
            return chatRunService.findOwnedRunsByIds(user, runIds).values().stream()
                    .filter(run -> run.runtimeProvider() != null && !run.runtimeProvider().isBlank())
                    .collect(Collectors.toMap(ChatRun::id, ChatRun::runtimeProvider, (left, right) -> left,
                            LinkedHashMap::new));
        } catch (RuntimeException ex) {
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.DATABASE_READ_FAILED,
                            "Assistant source lookup failed; returning history without source metadata")
                    .operation("chat-history.assistant-source.read")
                    .attribute("runCount", runIds.size())
                    .build(), ex);
            return Map.of();
        }
    }

    private MessageFeedbackDto toFeedbackDto(ChatMessageFeedback feedback) {
        return new MessageFeedbackDto(
                feedback.id(),
                feedback.messageId(),
                feedback.runId(),
                feedback.rating(),
                feedback.status(),
                feedback.reasonCode(),
                feedback.commentText(),
                feedback.metadata(),
                feedback.createdAt(),
                feedback.updatedAt()
        );
    }
}
