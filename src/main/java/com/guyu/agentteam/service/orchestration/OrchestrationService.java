package com.guyu.agentteam.service.orchestration;

import com.guyu.agentteam.common.Ids;
import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.common.Str;
import com.guyu.agentteam.dto.AddMembersRequest;
import com.guyu.agentteam.dto.ConversationDto;
import com.guyu.agentteam.dto.GroupChatRequest;
import com.guyu.agentteam.dto.MessageDto;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.AppLog;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.ConversationMember;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.repository.ConversationMemberRepository;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.service.AgentMemoryService;
import com.guyu.agentteam.service.AppLogService;
import com.guyu.agentteam.service.CoordinationLimitsService;
import com.guyu.agentteam.service.RoundIdleTimeoutException;
import com.guyu.agentteam.service.ContextCompressionService;
import com.guyu.agentteam.service.RoundStatsService;
import com.guyu.agentteam.service.ConversationService;
import com.guyu.agentteam.service.ConversationStreamSupport;
import com.guyu.agentteam.service.FileGrantService;
import com.guyu.agentteam.service.MessageService;
import com.guyu.agentteam.service.OpApprovalService;
import com.guyu.agentteam.service.SkillSupport;
import com.guyu.agentteam.service.tool.BrowserTools;
import com.guyu.agentteam.service.tool.ComputerTools;
import com.guyu.agentteam.service.tool.ImageGenerationTools;
import com.guyu.agentteam.service.tool.McpServerTools;
import com.guyu.agentteam.service.tool.OpRequestSink;
import com.guyu.agentteam.service.tool.ScheduledTaskTools;
import com.guyu.agentteam.service.tool.ViewImageTools;
import com.guyu.agentteam.service.tool.WorkspaceFileTools;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.accumulator.TextAccumulator;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.memory.LongTermMemoryMode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Mono;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * 编排者回复：用 AgentScope ReAct 循环驱动，配合 list_team / create_team / delegate / finish 四个工具实现团队协作。
 * 协作透明：编排者的每段发言、成员的输出都作为真实消息流式写入目标会话；
 * create_team 建群后协作过程进群，最终总结仍发回用户发起请求的会话。
 */
@Service
public class OrchestrationService {

    /** ReAct 迭代不设上限（int 最大值等效于关闭），总时长由「协作限制」设置兜底 */
    private static final int MAX_ITERS = Integer.MAX_VALUE;

    private final AgentRepository agents;
    private final ConversationMemberRepository members;
    private final ConversationStreamSupport support;
    private final ConversationService conversationService;
    private final AgentModelFactory modelFactory;
    private final WorkspaceFileTools fileTools;
    private final ImageGenerationTools imageTools;
    private final ViewImageTools viewTools;
    private final FileGrantService fileGrants;
    private final OpApprovalService approval;
    private final AppLogService appLogs;
    private final CoordinationLimitsService limitsService;
    /** 回合总时长看门狗：到点强制掐断仍未结束的回合（覆盖 blockLast 计时区外的注册/构建阶段） */
    private final ScheduledExecutorService roundWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "round-watchdog");
        t.setDaemon(true);
        return t;
    });
    private final ContextCompressionService compression;
    private final RoundStatsService roundStats;
    private final AgentMemoryService memoryService;
    private final com.guyu.agentteam.service.tool.ScheduledTaskTools taskTools;
    private final com.guyu.agentteam.service.tool.BackgroundTaskTools bgTools;
    private final com.guyu.agentteam.service.BackgroundTaskManager bgTasks;
    private final MessageService messageService;
    private final MessageRepository messages;
    private final SkillSupport skillSupport;
    private final com.guyu.agentteam.service.tool.WebTools webTools;
    private final com.guyu.agentteam.service.tool.SkillTools skillTools;
    private final BrowserTools browserTools;
    private final ComputerTools computerTools;
    private final com.guyu.agentteam.service.PlanConfirmService planConfirm;
    private final com.guyu.agentteam.service.tool.AskUserTools askUserTools;
    private final com.guyu.agentteam.service.AskUserService askUsers;
    private final com.guyu.agentteam.service.McpServerService mcpServers;
    /** 进行中的编排运行：会话ID（含协作中创建的项目群ID）→ 运行句柄，用于用户终止 */
    private final Map<String, RunHandle> runs = new ConcurrentHashMap<>();

    public OrchestrationService(AgentRepository agents, ConversationMemberRepository members,
                                ConversationStreamSupport support, ConversationService conversationService,
                                AgentModelFactory modelFactory, WorkspaceFileTools fileTools,
                                ImageGenerationTools imageTools, ViewImageTools viewTools,
                                FileGrantService fileGrants, OpApprovalService approval,
                                AppLogService appLogs, CoordinationLimitsService limitsService,
                                ContextCompressionService compression,
                                AgentMemoryService memoryService,
                                com.guyu.agentteam.service.tool.ScheduledTaskTools taskTools,
                                com.guyu.agentteam.service.tool.BackgroundTaskTools bgTools,
                                MessageService messageService, MessageRepository messages,
                                SkillSupport skillSupport,
                                com.guyu.agentteam.service.tool.WebTools webTools,
                                com.guyu.agentteam.service.tool.SkillTools skillTools,
                                BrowserTools browserTools,
                                com.guyu.agentteam.service.tool.AskUserTools askUserTools,
                                com.guyu.agentteam.service.AskUserService askUsers,
                                ComputerTools computerTools,
                                com.guyu.agentteam.service.McpServerService mcpServers,
                                com.guyu.agentteam.service.PlanConfirmService planConfirm,
                                com.guyu.agentteam.service.BackgroundTaskManager bgTasks,
                                RoundStatsService roundStats) {
        this.agents = agents;
        this.members = members;
        this.support = support;
        this.conversationService = conversationService;
        this.modelFactory = modelFactory;
        this.fileTools = fileTools;
        this.imageTools = imageTools;
        this.viewTools = viewTools;
        this.fileGrants = fileGrants;
        this.approval = approval;
        this.appLogs = appLogs;
        this.limitsService = limitsService;
        this.compression = compression;
        this.roundStats = roundStats;
        this.memoryService = memoryService;
        this.taskTools = taskTools;
        this.bgTools = bgTools;
        this.messageService = messageService;
        this.messages = messages;
        this.skillSupport = skillSupport;
        this.webTools = webTools;
        this.skillTools = skillTools;
        this.browserTools = browserTools;
        this.askUserTools = askUserTools;
        this.askUsers = askUsers;
        this.computerTools = computerTools;
        this.mcpServers = mcpServers;
        this.planConfirm = planConfirm;
        this.bgTasks = bgTasks;
    }

    /** 该会话是否有进行中的协作回合（含 delegate 注册的项目群段）：后台任务唤醒的忙碌判定用 */
    public boolean isRunActive(String conversationId) {
        return runs.containsKey(conversationId);
    }

    public void run(SseEmitter emitter, Conversation conv, Agent orchestrator, ModelPreset preset,
                    ConversationStreamSupport.TaskTag taskTag) {
        // 可变列表：add_member 中途拉人后，delegate/list_team 立即可见新成员
        List<Agent> team = new ArrayList<>(teamPool(conv, orchestrator));
        RunHandle handle = new RunHandle();
        handle.taskTag = taskTag;
        handle.orchestratorName = orchestrator.getName();
        handle.mode = "single".equals(conv.getType()) ? "task" : "team";
        if (runs.putIfAbsent(conv.getId(), handle) != null) {
            // 同一会话已有协作在跑（典型：协作进行中又在项目群发消息，新轮走到这里）：拒绝重叠开轮。
            // 若直接 put 覆盖，旧 handle 收尾按 keys 盲删会把仍在运行的新句柄抹出注册表，
            // stop/审批取消/提问取消将从此找不到目标、协作无法终止
            String err = "「" + orchestrator.getName() + "」当前会话已有协作正在进行，本条消息未触发新一轮，"
                    + "请等当前协作结束后再试";
            support.persistError(conv, orchestrator, err);
            support.send(emitter, "reply_error", Map.of(
                    "agentId", orchestrator.getId(),
                    "error", err,
                    "conversationId", conv.getId()));
            return;
        }
        handle.keys.add(conv.getId());
        // 后台任务完成时会话忙碌而暂存的附注：编排开轮时取走并入编排者系统提示（取走即清，只随首次
        // 尝试注入，纠正重试轮不重复带）。单聊/主持群的所有回复轮都走编排——不在这里取，忙碌附注
        // 将永远无人消费（智能体永远不知道任务已结束）。与 ChatStreamService 普通轮同一先例
        String bgNotes = bgTasks.drainMergeNotes(conv.getId());
        // 协作目标会话：默认是当前会话，create_team 后切到项目群
        AtomicReference<Conversation> target = new AtomicReference<>(conv);
        AtomicReference<String> createdGroupId = new AtomicReference<>();

        // 单聊横幅显示「执行任务」：编排者还没真正协调谁；建群（create_team）后才切「协调团队」。
        // 任务协作群（collab 轮的 group 会话）从一开始就是团队协作
        long runStartMs = System.currentTimeMillis();
        sendCoordination(emitter, "coordination_start", orchestrator, conv.getId(), handle.mode);
        // 最多三轮（首次 + 两次纠正）：任务触发轮若没有真实执行证据（纯文本收场、只调用了被拒绝/只读的工具、
        // 或协作任务没委派成员自己包揽），追加纠正指令自动重试；重试预算耗尽仍在群里明确报错，不留无声结束。
        // 仅限真正的定时任务轮（taskId 非空）：微信等后台通道只是借 TaskTag 携带放行策略，闲聊无需执行证据
        boolean taskTriggerRound = taskTag != null && taskTag.taskId() != null;
        boolean settled = true;
        for (int attempt = 0; attempt < 3; attempt++) {
            settled = runAgentRound(emitter, conv, target, orchestrator, preset, team, handle, createdGroupId,
                    attempt == 0 ? bgNotes : null);
            if (settled || !taskTriggerRound || attempt > 1 || handle.stopRequested.get()) break;
            String correction = "刚才一轮没有实际执行任务：可能只输出了任务卡 / 计划 / 总结文本，或调用工具被拒绝后就放弃、以「已经做过」为由只做了总结，"
                    + "或只是说「马上执行」却什么工具都没调就结束。\n"
                    + "请立即实际执行本轮任务内容：需要写改文件就实际调用文件工具；不要因为文件已存在或历史记录里有类似结果就跳过本轮，"
                    + "也不要用文字总结代替真实执行。\n"
                    + (taskTag.collab()
                            ? "这是协作任务：实现、测试等子任务必须用 delegate 委派给成员完成，你不能出题后又自己把解答和测试全部做完（那不是协作）。当前会话已是任务项目群，直接 delegate，无需再建群。\n"
                            : "需要成员参与就实际调用 delegate 工具把任务派给成员；若当前会话还不是项目群，先调用 create_team 建群再 delegate。\n");
            Message m = messageService.createUserMessage(conv, correction, List.of());
            m.setTaskId(taskTag.taskId());
            m.setTaskName(taskTag.taskName());
            messages.save(m);
            support.send(emitter, "user_message", MessageDto.from(m));
            appLogs.record(AppLog.TYPE_TASK, conv.getId(), orchestrator.getId(),
                    "定时任务「" + taskTag.taskName() + "」触发轮未实际执行（编排者「" + orchestrator.getName()
                            + "」，无委派/写改等有效操作），已追加纠正指令重试");
        }
        if (taskTriggerRound && !settled && !handle.stopRequested.get()) {
            String err = taskTag.collab()
                    ? "「" + orchestrator.getName() + "」任务触发连续三轮未实际委派成员执行，本轮任务已中止"
                    : "「" + orchestrator.getName() + "」任务触发连续三轮未实际执行，本轮任务已中止";
            support.persistError(conv, orchestrator, err, null, taskTag);
            support.send(emitter, "reply_error", Map.of(
                    "agentId", orchestrator.getId(),
                    "error", err,
                    "conversationId", conv.getId()));
            appLogs.record(AppLog.TYPE_TASK, conv.getId(), orchestrator.getId(),
                    "定时任务「" + taskTag.taskName() + "」重试后仍未实际执行，编排者「" + orchestrator.getName()
                            + "」已中止本轮");
            handle.roundFailed.set(true);
        }
        // 协作完整走完才把发起会话的图片标记为已阅（被终止过的不标）
        if (!handle.stopRequested.get()) {
            compression.markImagesConsumed(conv);
        }
        // 结束日志带耗时与收尾方式（用户中止 > 总时长超限 > 失败 > 正常完成，与 runAgentRound 内部
        // notifyCancelled 的判定顺序一致）：此前只有裸的「单聊任务结束」，看不出跑了多久、怎么收场
        long runCostMs = System.currentTimeMillis() - runStartMs;
        String outcome = handle.stopRequested.get() ? "stopped"
                : handle.watchdogFired.get() ? "watchdog"
                : handle.roundFailed.get() ? "error" : "completed";
        sendCoordination(emitter, "coordination_end", orchestrator, conv.getId(), handle.mode, runCostMs, outcome);
        String groupId = createdGroupId.get();
        if (groupId != null) {
            sendCoordinationForGroup(emitter, "coordination_end", orchestrator, groupId, runCostMs, outcome);
        }
        // 两参 remove：仅当键仍映射到本句柄才删——不误删后续轮次注册的新句柄
        handle.keys.forEach(k -> runs.remove(k, handle));
    }

    /**
     * 跑一轮编排者的 ReAct 循环。
     * 返回 true 表示本轮已「尘埃落定」无需重试：实际调用了工具、或被用户终止、或中途出错；
     * 返回 false 表示完整走完但零工具调用（纯文本回复）。
     */
    private boolean runAgentRound(SseEmitter emitter, Conversation conv, AtomicReference<Conversation> target,
                                  Agent orchestrator, ModelPreset preset, List<Agent> team, RunHandle handle,
                                  AtomicReference<String> createdGroupId, String bgNotes) {
        ConversationStreamSupport.TaskTag taskTag = handle.taskTag;
        ConversationStreamSupport.SegState seg = new ConversationStreamSupport.SegState();
        AtomicBoolean finished = new AtomicBoolean(false);
        // 结束日志的「失败」标注只看最后一轮：纠正重试前先清上一轮的失败标记
        handle.roundFailed.set(false);
        // 真实执行证据：委派/建群/被批准的写改或命令/生图。被拒绝的操作与只读工具（list_team）不算，
        // 否则「调了工具但全被拒/只是看看」的零产出轮次会逃过触发轮的纠正重试
        AtomicBoolean executed = new AtomicBoolean(false);
        // 是否委派过成员：协作任务（collab）必须委派，编排者自己写完交差（自问自答）不算实际执行
        AtomicBoolean delegated = new AtomicBoolean(false);
        // 工具运行观测：空闲看门狗据此豁免工具执行期的合法静默（审批卡等待都算「在跑」——
        // ask_user/审批/计划确认本身就是未结束的工具调用）；普通工具停滞超过上限不再豁免，
        // 同时把每次工具调用的开始/入参/耗时落运行日志
        ConversationStreamSupport.ToolWatch toolWatch = new ConversationStreamSupport.ToolWatch(conv.getId());
        // 回合总时长看门狗：从本轮进入起算整体上限——blockLast 只在订阅后计时，工具注册/智能体构建
        // （计时区外）或流内静默挂死（模型/网关不响应且框架超时不覆盖）时它兜底强制掐断
        long roundStart = System.currentTimeMillis();
        int overallMinutes = limitsService.load().overallMinutes();
        ScheduledFuture<?> watchdog = roundWatchdog.schedule(() -> {
            if (handle.watchdogFired.compareAndSet(false, true)) {
                handle.watchdogCancel();
                handle.keys.forEach(key -> {
                    approval.cancelAllForConversation(key);
                    askUsers.cancelAllForConversation(key);
                    planConfirm.cancelAllForConversation(key);
                });
                appLogs.record(AppLog.TYPE_ERROR, target.get().getId(), orchestrator.getId(),
                        "回合总时长超过「回合限制」整体上限 " + overallMinutes + " 分钟（含工具注册与收尾），已自动中止");
            }
        }, overallMinutes, TimeUnit.MINUTES);

        // 回合开始先预告「谁在思考」：压缩摘要/构建智能体/首 token 的空窗期里没有其他事件，
        // 定时任务触发时用户只能干等；reply_start 到达后前端自动清除此预告
        try {
            support.send(emitter, "reply_pending", Map.of(
                    "agentId", orchestrator.getId(),
                    "conversationId", conv.getId()));
        } catch (UncheckedIOException ignored) {
            // 客户端已断开
        }

        Toolkit toolkit = new Toolkit();
        // 失败结果留痕：幻觉工具名（框架层 "Tool not found"）此前运行日志无记录、活动记录无原因
        support.wireToolErrorLog(toolkit, seg.toolErrorTexts, target.get().getId(), orchestrator);
        // 文件工具作用域跟随当前协作目标会话：建群前用发起会话授权，建群后切到项目群，群里的撤销立即生效。
        // 任务触发回合（taskTag 非空）是后台自动执行：按任务配置自动放行写改/命令，而非等待无人响应的审批卡片
        boolean background = taskTag != null;
        boolean fromWechat = taskTag != null && taskTag.taskId() == null;
        OpRequestSink sink = (opType, opTarget, detail, reason) -> {
            boolean allowed = approval.approve(emitter, orchestrator, target.get().getId(), opType, opTarget, detail, reason,
                    background, taskTag != null && taskTag.autoWrite(), taskTag != null && taskTag.autoShell(),
                    taskTag != null && taskTag.autoBrowser(), seg.toolLog);
            if (allowed) executed.set(true);
            return allowed;
        };
        toolkit.registerTool(fileTools.toolsFor(() -> target.get().getId(), sink));
        fileTools.registerShellTool(toolkit, () -> target.get().getId(), sink);
        fileTools.registerDeleteTool(toolkit, () -> target.get().getId(), sink);
        // 后台任务工具：编排者同样可把长命令放目标会话后台（唤醒也落在目标会话）
        bgTools.register(toolkit, () -> target.get().getId(), orchestrator::getId, sink);
        new McpServerTools(mcpServers, sink).register(toolkit);
        imageTools.register(toolkit, orchestrator, support.imageListener(emitter, () -> target.get().getId(), orchestrator));
        viewTools.register(toolkit, () -> target.get().getId());
        webTools.register(toolkit, support.webListener(emitter, () -> target.get().getId(), orchestrator, seg.webLog));
        // 微信轮无法弹审批卡片，浏览器操作必然被拒：说了「请勿调用」不如直接不挂工具
        if (!fromWechat) {
            browserTools.register(toolkit, () -> target.get().getId(), sink,
                    support.browserListener(emitter, () -> target.get().getId(), orchestrator, seg.browseLog));
        }
        // 本机键鼠操控：后台轮（定时任务/微信）无人审批，一律不挂
        if (!background) {
            computerTools.register(toolkit, () -> target.get().getId(), sink);
        }
        skillTools.register(toolkit, orchestrator, sink, () -> target.get().getId());
        // MCP 服务器工具：调用按服务器弹审批卡；微信轮无人看卡，同浏览器策略直接不挂
        if (!fromWechat) {
            java.util.Set<String> usedNames = new java.util.HashSet<>();
            for (String mcpId : mcpServers.connectedEnabledIds()) {
                mcpServers.registerInto(toolkit, usedNames, mcpId, sink);
            }
        }
        toolkit.registerTool(new TeamTools(emitter, conv, target, orchestrator, team, seg, finished, createdGroupId, handle, executed, delegated, planConfirm));
        // 定时任务工具：会话跟随协作目标（建群后任务绑定项目群），创建的任务归编排者名下；
        // 微信发起的协作轮不挂（微信用户看不到应用内任务会话，同 ChatStreamService 的处理）
        if (!fromWechat) {
            taskTools.register(toolkit, () -> target.get().getId(), orchestrator::getId,
                    () -> taskTag != null ? taskTag.taskName() : null, sink);
        }
        // 提问工具：编排者直接问用户（卡片在当前协作会话弹出）；后台轮没人在卡片前，不挂
        if (taskTag == null) {
            askUserTools.register(toolkit, emitter, orchestrator, () -> target.get().getId(), null, null);
        }

        // 本轮注入上下文的 token 估算量（系统提示 + 历史）与压缩预算在回合开始时推送，前端输入区常驻指示随之更新
        String sysPrompt = buildSysPrompt(orchestrator, team, conv.getId(), background, fromWechat,
                taskTag != null && taskTag.autoBrowser(), bgNotes);
        // 触发判定与指示同一口径：系统提示词 + 工具定义 + 拼装输入（unscoped，含署名等拼装文本）的 token 估算。
        // 工具定义与 ChatStreamService 触发线（12-07 补齐）对齐：挂大量 MCP/技能时协作首轮（无锚点）
        // 不至于指示条亮了而后端触发线永不到线；锚点落地后 max 本就覆盖工具，这里补的是无锚点窗口
        long totalTokens = ConversationStreamSupport.estimateTokens(sysPrompt)
                + ConversationStreamSupport.toolDefsTokens(toolkit)
                + ConversationStreamSupport.contextTokens(null,
                        support.visionFilteredInput(conv, orchestrator, support.singleChatInputUnscoped(conv.getId())));
        // 实测锚点参与触发判定：估算只少不多，上一轮 provider 数出的注入量更准，取 max 后触发线与指示条同源
        Long prevAnchor = conv.getLastContextTokens();
        if (prevAnchor != null && prevAnchor > totalTokens) {
            totalTokens = prevAnchor;
        }
        support.compactExplicit(emitter, conv, orchestrator, totalTokens);
        // 视觉门控：编排者模型不支持图片输入时剥掉图片视觉块（附件注记保留，指示条与正式注入同口径）
        List<Msg> roundInput = support.visionFilteredInput(conv, orchestrator, support.singleChatInput(conv.getId()));
        // 分项估算回合内只算一次：回合开始的指示条推送与此后每次模型调用结束的实测刷新共用同一组数字
        long[] estParts = support.tokenParts(conv.getId(), sysPrompt, roundInput);
        long toolDefsTokens = ConversationStreamSupport.toolDefsTokens(toolkit);
        AtomicLong ctxAnchor = new AtomicLong(prevAnchor != null ? prevAnchor : 0);
        support.sendContextSize(emitter, conv, orchestrator, estParts, toolDefsTokens, null);

        ReActAgent.Builder builder = ReActAgent.builder()
                .name(orchestrator.getName())
                .sysPrompt(sysPrompt)
                // 会话级点选与出线同源（与 replyOne 路径一致）：消息页切换的模型/档位在编排路径同样生效，
                // 否则单聊主回复（永远走编排）点选后毫无效果，视觉门控/压缩预算的解析口径也会错位
                .model(modelFactory.create(orchestrator, preset, false, conv.getModelName(), conv.getReasoningEffort()))
                .toolkit(toolkit);
        skillSupport.applySkillsFor(conv.getId(), builder, orchestrator);
        ReActAgent agent = builder
                .maxIters(MAX_ITERS)
                .modelExecutionConfig(ConversationStreamSupport.modelCallExecutionConfig())
                .toolExecutionConfig(ConversationStreamSupport.toolCallExecutionConfig())
                .longTermMemory(memoryService.store(orchestrator.getId()))
                .longTermMemoryMode(LongTermMemoryMode.AGENT_CONTROL)
                .build();
        handle.running.add(agent);
        boolean ok = true;
        try {
            agent.streamEvents(roundInput)
                    .takeUntilOther(handle.cancelSignal())
                    .doOnNext(e -> {
                        if (e.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
                            if (finished.get()) return;
                            String delta = ((TextBlockDeltaEvent) e).getDelta();
                            if (seg.msg.get() == null && delta.isBlank()) return;
                            if (seg.msg.get() == null) support.openSegment(emitter, target.get(), orchestrator, seg, handle.taskTag);
                            seg.text.add(TextBlock.builder().text(delta).build());
                            support.send(emitter, "delta", Map.of(
                                    "messageId", seg.msg.get().getId(),
                                    "delta", delta,
                                    "conversationId", target.get().getId()));
                            // 字数限制开启的智能体：正文按独立行 --- 分隔符切成多条消息（长内容分条发出）
                            support.splitSegmentOnMarker(emitter, target.get(), orchestrator, seg, handle.taskTag);
                        } else if (e.getType() == AgentEventType.THINKING_BLOCK_DELTA) {
                            seg.thinking.append(((ThinkingBlockDeltaEvent) e).getDelta());
                            // 推理模型的思考过程流式透出：气泡未打开时前端显示在思考条，打开后显示在气泡内
                            support.send(emitter, "thinking_delta", ConversationStreamSupport.thinkingPayload(
                                    orchestrator.getId(), target.get().getId(), seg, ((ThinkingBlockDeltaEvent) e).getDelta()));
                        } else if (e.getType() == AgentEventType.TOOL_CALL_START) {
                            ToolCallStartEvent startEv = (ToolCallStartEvent) e;
                            toolWatch.start(startEv.getToolCallId(), startEv.getToolCallName());
                            // 工具调用会把一次发言切成多段：先收口当前文本段
                            support.closeSegment(emitter, target.get(), orchestrator, seg);
                            String tool = startEv.getToolCallName();
                            if (!ConversationStreamSupport.selfReportedTool(tool)) {
                                support.toolActivity(emitter, target.get(), orchestrator, seg, tool, true, null, null, null);
                            }
                        } else if (e.getType() == AgentEventType.TOOL_RESULT_END) {
                            ToolResultEndEvent endEv = (ToolResultEndEvent) e;
                            toolWatch.end(endEv.getToolCallId(), endEv.getState(),
                                        ConversationStreamSupport.peekToolError(endEv.getToolCallId(), seg.toolErrorTexts));
                            String tool = endEv.getToolCallName();
                            if (!ConversationStreamSupport.selfReportedTool(tool)) {
                                support.toolActivity(emitter, target.get(), orchestrator, seg, tool, false, endEv.getState(),
                                        ConversationStreamSupport.mergeAskDigest(tool,
                                                ConversationStreamSupport.takeToolArgs(endEv.getToolCallId(),
                                                        seg.toolArgs, seg.toolArgBuf),
                                                askUsers.pollDigest(target.get().getId())),
                                        ConversationStreamSupport.takeToolError(endEv.getToolCallId(), seg.toolErrorTexts));
                            }
                        } else if (e.getType() == AgentEventType.TOOL_CALL_DELTA
                                || e.getType() == AgentEventType.TOOL_CALL_END) {
                            toolWatch.onArgsEvent(e);
                            ConversationStreamSupport.accumulateToolArgs(e, seg.toolArgBuf, seg.toolArgs);
                        } else if ("MODEL_CALL_END".equals(e.getType().name())) {
                            // 实测锚点（同 ChatStreamService）：provider 数出的真实注入量覆盖会话锚点并实时刷新指示条。
                            // 锚点记在发起会话（conv）——指示条口径一直是 conv，协作目标群由成员回复路径自行锚定。
                            // 按 name 匹配：== 比较在同一 JVM 里曾出现同为该事件却恒 false 的怪象
                            io.agentscope.core.model.ChatUsage u = e instanceof ModelCallEndEvent
                                    ? ((ModelCallEndEvent) e).getUsage()
                                    : null;
                            if (u != null && u.getInputTokens() > 0) {
                                long measured = u.getInputTokens();
                                ctxAnchor.set(measured);
                                // 持久锚点只在本会话自体上下文时写入：协作目标群不是发起会话时（单聊发起、
                                // create_team 后 target 切走），工具循环上下文含任务全文与成员输出——这些
                                // 落在项目群历史里、不进发起单聊的下一轮注入，把循环峰值写进发起会话锚点
                                // 会把下轮压缩触发线顶到虚高、误把不大的单聊历史滚入摘要（不可逆）。
                                // target==conv（建群前的循环段、群内主持协作）成员输出本就进本会话，照常落锚。
                                // 指示条刷新不受此限：指示口径一直是发起会话，协作期间的实时高度本就该可见
                                if (conv.getId().equals(target.get().getId())) {
                                    support.recordContextAnchor(conv, measured);
                                }
                                support.sendContextSize(emitter, conv, orchestrator, estParts, toolDefsTokens, measured);
                            }
                        }
                    })
                    // 空闲看门狗：事件间隔（且无普通工具停滞超限）超过空闲上限即收尾，挂死不再白等整体上限；
                    // 整体上限从本轮进入起算（含注册/构建），剩余不足按 1 秒兜底
                    .as(flux -> ConversationStreamSupport.idleGuard(
                            flux, limitsService.load().idleMinutes(), toolWatch))
                    .blockLast(Duration.ofMillis(Math.max(1000,
                            roundStart + Duration.ofMinutes(overallMinutes).toMillis()
                                    - System.currentTimeMillis())));
            support.closeSegment(emitter, target.get(), orchestrator, seg);
            // 终止/超时收尾：段间缓冲（思考、工具/联网/浏览活动）残留则补落一条消息，不让已流出内容消失
            support.persistResidue(target.get(), orchestrator, seg, handle.taskTag);
            if (handle.stopRequested.get() || handle.watchdogFired.get()) {
                notifyCancelled(emitter, conv, orchestrator, finished, handle.taskTag, handle.watchdogFired.get());
            }
        } catch (UncheckedIOException e) {
            // 客户端断开，SSE 已不可用：仍要补齐收尾——发起会话快照清理 + 群侧 coordination_end
            // （sendCrossConversation 自带扇出，不依赖已断的请求流），否则项目群的「协作中」
            // 横幅滞留到下一次协作完整走完才落地
            try {
                String groupId = createdGroupId.get();
                if (groupId != null) {
                    sendCoordinationForGroup(emitter, "coordination_end", orchestrator, groupId);
                }
                support.endRound(conv.getId(), emitter);
            } catch (Exception ignored) {
                // 断开路径的收尾尽力而为
            }
            // 两参 remove：仅当键仍映射到本句柄才删，不误删后续轮次注册的新句柄
            handle.keys.forEach(k -> runs.remove(k, handle));
            throw e;
        } catch (Exception e) {
            ok = false;
            support.closeSegment(emitter, target.get(), orchestrator, seg);
            support.persistResidue(target.get(), orchestrator, seg, handle.taskTag);
            boolean idleTimeout = e instanceof RoundIdleTimeoutException;
            boolean watchdogFired = handle.watchdogFired.get();
            boolean timeout = ConversationStreamSupport.isBlockingTimeout(e);
            // 看门狗到点掐断按「总时长超限」标注（不置 stopRequested，避免误报成用户终止）；
            // 只有 stopRequested 才按用户终止处理：异常链里的 InterruptedException 未必来自用户
            // （框架/传输层超时都可能夹带），凭它判定曾把协作超时误报成「用户终止」
            if (watchdogFired) {
                notifyCancelled(emitter, conv, orchestrator, finished, handle.taskTag, true);
            } else if (handle.stopRequested.get()) {
                notifyCancelled(emitter, conv, orchestrator, finished, handle.taskTag, false);
            } else {
                String err = idleTimeout ? (e.getMessage() != null ? e.getMessage() : "回合空闲超时，已中止")
                        : timeout ? "编排超时，已中止"
                        : (e.getMessage() == null ? e.toString() : e.getMessage());
                handle.roundFailed.set(true);
                // 消息给用户简短提示，日志补全异常链（两类超时另记对应上限，便于核对配置；
                // 空闲超时文案由看门狗给出：常规是「回合空闲」、工具停滞则点名工具）
                support.persistError(conv, orchestrator, "「" + orchestrator.getName() + "」编排失败：" + err,
                        idleTimeout ? err + "（空闲上限 " + limitsService.load().idleMinutes() + " 分钟）；"
                                + ConversationStreamSupport.errorDetail(e)
                        : timeout ? "协作整体上限 " + overallMinutes + " 分钟；"
                                + ConversationStreamSupport.errorDetail(e)
                                : ConversationStreamSupport.errorDetail(e),
                        handle.taskTag);
                support.send(emitter, "reply_error", Map.of(
                        "agentId", orchestrator.getId(),
                        "error", "编排失败：" + err,
                        "conversationId", conv.getId()));
            }
        } finally {
            watchdog.cancel(false);
            handle.running.remove(agent);
            agent.close();
        }
        return !ok || handle.stopRequested.get()
                || (taskTag == null ? executed.get()
                        : executed.get() && (!taskTag.collab() || delegated.get()));
    }

    @jakarta.annotation.PreDestroy
    void shutdownWatchdog() {
        roundWatchdog.shutdownNow();
    }

    /** 终止指定会话进行中的编排协作，返回是否找到了运行中的协作 */
    public boolean stop(String conversationId) {
        RunHandle handle = runs.get(conversationId);
        if (handle == null) return false;
        // 直接掐断在途的模型请求/审批等待：框架 interrupt 只在迭代间生效，长调用会拖住终止
        handle.requestCancel();
        handle.running.forEach(ReActAgent::interrupt);
        // 卡在审批等待的请求按拒绝唤醒，前端同步关闭卡片；提问卡片与计划确认卡的等待一并按终止唤醒
        handle.keys.forEach(key -> {
            approval.cancelAllForConversation(key);
            askUsers.cancelAllForConversation(key);
            planConfirm.cancelAllForConversation(key);
        });
        appLogs.record(AppLog.TYPE_COORDINATION, conversationId, null,
                ("team".equals(handle.mode) ? "用户手动终止团队协作" : "用户手动终止任务")
                        + "（编排者「" + handle.orchestratorName + "」）");
        return true;
    }

    /** 一次编排运行的取消句柄：登记运行中的 ReActAgent，终止时用框架 interrupt 中断其流式循环 */
    private static final class RunHandle {
        final AtomicBoolean stopRequested = new AtomicBoolean(false);
        /** 看门狗已强制掐断（与用户终止区分标签，提示「总时长超限」而非「手动终止」） */
        final AtomicBoolean watchdogFired = new AtomicBoolean(false);
        /** 最后一轮尝试是否以异常失败（coordination_end 日志据此标「失败」；每轮尝试开始时清零） */
        final AtomicBoolean roundFailed = new AtomicBoolean(false);
        /** 定时任务回合标注：任务触发的协作把本轮消息全部打上来源任务 */
        ConversationStreamSupport.TaskTag taskTag;
        /** 发起本次协作的编排者名字（多编排者场景下日志区分用） */
        String orchestratorName;
        /** 协调横幅模式：task=单聊执行任务 / team=团队协作（群聊或已建群），日志文案据此区分 */
        String mode;
        /** 计划确认：本轮已获用户批准的计划（会话开启确认时 create_team/delegate 的前置门禁） */
        final AtomicBoolean planApproved = new AtomicBoolean(false);
        /** 运行中的 ReActAgent（编排者本人 + 正在执行 delegate 的成员） */
        final Set<ReActAgent> running = ConcurrentHashMap.newKeySet();
        /** 该运行注册过的所有会话ID（发起请求的单聊 + 协作中创建的项目群） */
        final Set<String> keys = ConcurrentHashMap.newKeySet();
        /** 终止通知回调：每个流式调用独立注册；不能用共享 Future——订阅被取消会连带 cancel 连坐他人 */
        private final Set<Runnable> cancelListeners = ConcurrentHashMap.newKeySet();

        void requestCancel() {
            stopRequested.set(true);
            cancelListeners.forEach(Runnable::run);
        }

        /** 看门狗到点掐断：不置 stopRequested（标签留给「总时长超限」），只断流与中断在跑的调用 */
        void watchdogCancel() {
            cancelListeners.forEach(Runnable::run);
            running.forEach(ReActAgent::interrupt);
        }

        /** 取消信号：终止时立即完成；每个订阅独立注册，流的正常结束只注销自己 */
        Mono<Void> cancelSignal() {
            return Mono.create(sink -> {
                Runnable notify = () -> sink.success(null);
                sink.onDispose(() -> cancelListeners.remove(notify));
                // 先注册后检查，堵住「注册前已终止」的竞态窗口；重复 success 幂等
                cancelListeners.add(notify);
                if (stopRequested.get()) {
                    notify.run();
                }
            });
        }
    }

    /** 终止提示：finish 已提交过总结就不补，避免画蛇添足；单聊是执行任务（文案「任务」），群聊才是「协作」 */
    private void notifyCancelled(SseEmitter emitter, Conversation conv, Agent orchestrator, AtomicBoolean finished,
                                 ConversationStreamSupport.TaskTag tag, boolean byWatchdog) {
        if (finished.get()) return;
        String text = byWatchdog ? "回合总时长超限，已自动终止"
                : "single".equals(conv.getType()) ? "任务已被用户手动终止" : "协作已被用户手动终止";
        support.persistError(conv, orchestrator, text, null, tag);
        support.send(emitter, "reply_error", Map.of(
                "agentId", orchestrator.getId(),
                "error", text,
                "conversationId", conv.getId()));
    }

    /**
     * 协调状态事件：客户端断开后静默忽略。coordination_start 携带 mode：task=单聊执行任务
     * （编排者自己干活），team=团队协作（已建群/在群里协调）——前端据此显示不同横幅文案
     */
    private void sendCoordination(SseEmitter emitter, String event, Agent agent, String conversationId, String mode) {
        sendCoordination(emitter, event, agent, conversationId, mode, null, null);
    }

    /** 协调状态事件：客户端断开后静默忽略。coordination_start 携带 mode：task=单聊执行任务
     * （编排者自己干活），team=团队协作（已建群/在群里协调）——前端据此显示不同横幅文案。
     * 结束事件额外带 durationMs/outcome（completed/stopped/watchdog/error），运行日志据此补耗时与收尾方式 */
    private void sendCoordination(SseEmitter emitter, String event, Agent agent, String conversationId, String mode,
                                  Long durationMs, String outcome) {
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("agentId", agent.getId());
            data.put("agentName", agent.getName());
            data.put("conversationId", conversationId);
            if (mode != null) {
                data.put("mode", mode);
            }
            if (durationMs != null) {
                data.put("durationMs", durationMs);
            }
            if (outcome != null) {
                data.put("outcome", outcome);
            }
            support.send(emitter, event, data);
        } catch (UncheckedIOException ignored) {
            // 客户端已断开
        }
    }

    /** 协调状态事件发往协作中新建的项目群：另按群登记快照并扇出给群观察者，群里的协调条切换/重进后可恢复 */
    private void sendCoordinationForGroup(SseEmitter emitter, String event, Agent agent, String conversationId) {
        sendCoordinationForGroup(emitter, event, agent, conversationId, null, null);
    }

    private void sendCoordinationForGroup(SseEmitter emitter, String event, Agent agent, String conversationId,
                                          Long durationMs, String outcome) {
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("agentId", agent.getId());
            data.put("agentName", agent.getName());
            data.put("conversationId", conversationId);
            data.put("mode", "team");
            if (durationMs != null) {
                data.put("durationMs", durationMs);
            }
            if (outcome != null) {
                data.put("outcome", outcome);
            }
            support.sendCrossConversation(emitter, event, conversationId, data);
        } catch (UncheckedIOException ignored) {
            // 客户端已断开
        }
    }

    /** 可委派的团队成员：群聊取群成员，单聊取同一用户的全部其他智能体 */
    private List<Agent> teamPool(Conversation conv, Agent orchestrator) {
        if ("group".equals(conv.getType())) {
            return members.findByConversationIdOrderByCreatedAtAsc(conv.getId()).stream()
                    .map(ConversationMember::getAgentId)
                    .map(agents::findById)
                    .flatMap(Optional::stream)
                    .filter(a -> !a.getId().equals(orchestrator.getId()))
                    .toList();
        }
        return agents.findByOrderByCreatedAtAsc().stream()
                .filter(a -> a.getUserId() != null && a.getUserId().equals(orchestrator.getUserId()))
                .filter(a -> !a.getId().equals(orchestrator.getId()))
                .toList();
    }

    private String buildSysPrompt(Agent orchestrator, List<Agent> team, String conversationId,
                                  boolean background, boolean fromWechat, boolean autoBrowser, String bgNotes) {
        StringBuilder sb = new StringBuilder();
        String base = orchestrator.getSystemPrompt();
        if (!Str.isBlank(base)) {
            sb.append(base.trim()).append("\n\n");
        }
        sb.append("你是智能体团队的编排者（").append(orchestrator.getName())
                .append("），职责是理解用户需求，协调团队成员分工完成，并给出最终总结。\n")
                .append("协作规范：\n");
        Boolean planFlag = conversationService.getEntity(conversationId).getPlanConfirm();
        if (!background && (planFlag == null || planFlag)) {
            sb.append("0. 本会话开启了任务计划确认：需要 create_team/delegate 协作推进的多步任务，")
                    .append("必须先调用 submit_plan 提交执行计划（谁负责什么、什么顺序、产出什么），用户批准后再推进；")
                    .append("用户取消计划时按其新指示调整后重新提交。直接回答的简单问题、无需协作的任务不需要提交计划。\n");
        }
        sb.append("1. 先调用 list_team 了解可委派的成员及其职责和能力。\n")
                .append("2. 只要本次任务需要委派任何成员参与（哪怕只有 1 个），就必须在第一次 delegate 之前先调用 create_team 创建项目群，之后所有安排和委派都在群里进行——你、参与的成员和用户共同构成协作多方。只有完全不需要任何成员、你独立完成时，才可以不建群。若当前会话已经是群聊（如任务项目群），直接 delegate 即可，无需 create_team。\n")
                .append("3. 把需求拆解为子任务，用 delegate 依次委派给最合适的成员（按成员能力匹配，涉及生成/绘制图片的任务只能委派给具备图像生成能力的成员）；任务描述要完整明确，包含必要的上下文、要求和期望产出。协作中途发现缺少具备特定能力或职责的成员时，可调用 add_member 把他拉进当前项目群，再委派任务给他。\n")
                .append("4. 成员的输出会直接展示给用户，委派时的任务卡不会在群里展示（仅记入运行日志）；你要在每次委派前后用简短的自然语言说明把什么任务委派给了谁、为什么这样安排，不要复述成员的完整输出或任务卡原文。某步操作被拒绝（如终端命令未获授权）时，要在群里简短说明情况和你的调整方案，不要默默跳过。\n")
                .append("5. 相互独立的子任务可在同一轮并行委派（一次消息里发多个 delegate，如让 A 调研资料的同时让 B 准备素材），并行能明显缩短总耗时；涉及写文件/执行命令的子任务、或有先后依赖的子任务（例如先实现再验证、后一步要用前一步的产出）必须串行——等前一成员的结果返回后再派下一个。无论并行还是串行，每个 delegate 的任务描述都要完整自包含（成员看不到对话上下文和其他成员的输出），全部成员返回后你汇总结果再推进。\n");
        if (team.isEmpty()) {
            sb.append("6. 当前团队没有其他成员，你自己完成任务后调用 finish 总结。\n");
        } else {
            sb.append("6. 所有工作完成后必须调用 finish，summary 写给用户的最终总结答复，总结会先完整公示在项目群（如有），再发回用户发起请求的会话。\n");
        }
        sb.append("7. 如果任务要求把成果写到文件，委派时要把期望的输出路径（相对工作区根目录）写进任务描述，并提醒成员调用 write_file 完成写入。\n");
        // 微信发起的协作轮不注入定时任务机制（工具同样不挂）：任务结果微信侧不可见
        if (!fromWechat) {
            sb.append("8. ").append(ScheduledTaskTools.scheduleHint(true)).append('\n');
            sb.append("9. ").append(ScheduledTaskTools.triggerHint(true)).append('\n');
        }
        // 成员能力清单：让编排者无需逐个试探就知道谁能绘图，委派才能精准
        List<Agent> drawers = team.stream().filter(imageTools::hasCapability).toList();
        if (imageTools.hasCapability(orchestrator)) {
            sb.append("你本人具备图像生成能力（generate_image 工具），可直接完成简单的生图请求。\n");
        }
        if (!drawers.isEmpty()) {
            sb.append("具备图像生成（绘图）能力的成员：")
                    .append(drawers.stream().map(Agent::getName).collect(Collectors.joining("、")))
                    .append("。涉及绘图/生成图片的子任务必须委派给这些成员，其余成员无法生成图片。\n");
        } else if (!team.isEmpty()) {
            sb.append("当前所有成员均不具备图像生成能力，涉及绘图的任务请自行完成或向用户说明。\n");
        }
        sb.append(fileTools.promptNote(conversationId, background, fromWechat));
        // 工作区协作指令（AGENTS.md）：随编排目标会话动态切换，建群/切目标后即时生效
        String wsInstruction = fileTools.instructionNote(conversationId);
        if (!Str.isBlank(wsInstruction)) {
            sb.append("\n\n").append(wsInstruction);
        }
        // 微信轮浏览器工具不注册（见 runAgentRound），使用说明一并省略
        if (!fromWechat) {
            sb.append("\n\n").append(browserTools.promptNote(background, autoBrowser));
        }
        if (!background) {
            sb.append("\n\n").append(computerTools.promptNote());
        }
        // MCP 服务器使用说明（有配置说明的服务器才注入）：让编排者知道各服务器的适用边界，别用错服务器干活
        String mcpNotes = mcpServers.usageNotes();
        if (!Str.isBlank(mcpNotes)) {
            sb.append("\n\n").append(mcpNotes);
        }
        sb.append("\n");
        // 回复语言跟随系统设置；行动纪律同样约束编排者本人：亲自执行的简单请求不许用「我去安排」空承诺收尾
        sb.append('\n').append(support.languageNote());
        sb.append('\n').append(support.ACTION_DISCIPLINE).append('\n');
        // 回复字数软引导（max≤0 不注入）：教模型简明发言、长内容按 --- 分隔成多条消息
        String lengthHint = ConversationStreamSupport.replyLengthHint(orchestrator, true);
        if (!Str.isBlank(lengthHint)) {
            sb.append('\n').append(lengthHint).append('\n');
        }
        // 后台任务结束的忙碌附注（编排开轮时取走）：与 ChatStreamService 普通轮同口径拼进系统提示
        if (!Str.isBlank(bgNotes)) {
            sb.append('\n').append(bgNotes.trim()).append('\n');
        }
        String digestBlock = compression.promptBlock(conversationId);
        if (digestBlock != null) {
            sb.append('\n').append(digestBlock).append('\n');
        }
        String memory = memoryService.promptBlock(orchestrator.getId());
        if (!Str.isBlank(memory)) {
            sb.append('\n').append(memory).append('\n');
        }
        return sb.toString();
    }

    /** 注册给编排者 ReAct 循环的协作工具 */
    public class TeamTools {

        private final SseEmitter emitter;
        /** 用户发起请求的会话：finish 总结固定发回这里 */
        private final Conversation originConv;
        /** 协作目标会话：create_team 后切到项目群 */
        private final AtomicReference<Conversation> target;
        private final Agent orchestrator;
        private final List<Agent> team;
        private final ConversationStreamSupport.SegState seg;
        private final AtomicBoolean finished;
        private final AtomicReference<String> createdGroupId;
        private final RunHandle handle;
        /** 真实执行证据：委派/建群即置位，供触发轮「零执行纠正重试」判定 */
        private final AtomicBoolean executed;
        /** 委派成员证据：协作任务的实际执行以它为准 */
        private final AtomicBoolean delegated;
        /** 任务计划确认：submit_plan 提交卡片、阻塞等用户决定；门禁状态记在 handle.planApproved */
        private final com.guyu.agentteam.service.PlanConfirmService planConfirm;

        TeamTools(SseEmitter emitter, Conversation originConv, AtomicReference<Conversation> target,
                  Agent orchestrator, List<Agent> team, ConversationStreamSupport.SegState seg,
                  AtomicBoolean finished, AtomicReference<String> createdGroupId, RunHandle handle,
                  AtomicBoolean executed, AtomicBoolean delegated,
                  com.guyu.agentteam.service.PlanConfirmService planConfirm) {
            this.emitter = emitter;
            this.originConv = originConv;
            this.target = target;
            this.orchestrator = orchestrator;
            this.team = team;
            this.seg = seg;
            this.finished = finished;
            this.createdGroupId = createdGroupId;
            this.handle = handle;
            this.executed = executed;
            this.delegated = delegated;
            this.planConfirm = planConfirm;
        }

        @Tool(name = "list_team", description = "查看当前可委派的团队成员名单及其职责与能力", readOnly = true)
        public String listTeam() {
            if (team.isEmpty()) {
                return "当前团队没有其他成员，你需要自己完成任务并调用 finish 总结。";
            }
            StringBuilder sb = new StringBuilder("团队成员：\n");
            for (Agent a : team) {
                sb.append("- ").append(a.getName());
                if (!Str.isBlank(a.getDescription())) {
                    sb.append("：").append(a.getDescription().trim());
                }
                if (imageTools.hasCapability(a)) {
                    sb.append("［具备图像生成/绘图能力，可委派绘图任务］");
                }
                sb.append("\n");
            }
            return sb.toString();
        }

        /**
         * 计划确认门禁：会话开启确认且非后台轮时，未获批准的计划先拦截协作推进。
         * 返回 null 表示放行；否则返回给模型的引导文本。
         */
        private String planGate(String action) {
            if (handle.planApproved.get() || handle.taskTag != null) {
                return null;
            }
            Boolean flag = originConv.getPlanConfirm();
            if (flag != null && !flag) {
                return null;
            }
            return "该会话开启了任务计划确认：请先调用 submit_plan 提交执行计划（谁负责什么、什么顺序、产出什么），"
                    + "用户批准后再" + action + "。若用户取消了计划，按对话中的新指示调整方案后重新 submit_plan，"
                    + "不要按被取消的原计划继续。";
        }

        @Tool(name = "submit_plan", description = "提交执行计划给用户确认（会话开启任务计划确认时，"
                + "create_team/delegate 的前置步骤）。计划卡片展示给用户：批准后本轮放行，继续推进；"
                + "取消则等待用户的新指示、调整后重新提交。直接回答无需协作的简单问题不需要本工具；"
                + "后台触发轮会明确提示无需确认")
        public String submitPlan(
                @ToolParam(name = "plan", required = true,
                        description = "执行计划：谁负责什么、什么顺序、产出什么，逐条列出")
                String plan) {
            if (handle.taskTag != null) {
                return "本轮是定时任务的后台触发，无需计划确认，直接推进即可。";
            }
            Boolean flag = originConv.getPlanConfirm();
            if (flag != null && !flag) {
                return "该会话未开启任务计划确认，直接推进即可，无需 submit_plan。";
            }
            if (handle.planApproved.get()) {
                return "本轮计划已经批准过，直接继续推进即可，无需重复提交。";
            }
            String body = plan == null || plan.isBlank() ? "" : plan.trim();
            if (body.isEmpty()) {
                return "提交失败：计划内容不能为空。请列出谁负责什么、什么顺序。";
            }
            boolean approved = planConfirm.submit(emitter, orchestrator, originConv.getId(), body);
            if (approved) {
                handle.planApproved.set(true);
                return "用户批准了执行计划，请立即按计划推进（需要协作就 create_team/delegate）。";
            }
            return "用户取消了该计划。请等待用户的新指示，或按对话中的新要求调整方案后重新 submit_plan；"
                    + "不要按被取消的原计划继续。";
        }

        @Tool(name = "create_team", concurrencySafe = false, description =
                "创建一个项目群，把完成该任务所需的成员拉进群里协作。只要需要委派成员参与（哪怕只有 1 个），"
                        + "必须先创建项目群再开始委派。创建后你的安排和委派的成员输出都会展示在群里，"
                        + "最终总结仍会发回用户发起请求的会话")
        public String createTeam(
                @ToolParam(name = "name", required = true, description = "群名称，简洁明了，如：排序功能开发群") String name,
                @ToolParam(name = "members", required = true, description = "要拉入群的成员名称，多个用逗号分隔，必须来自 list_team 名单") String members) {
            if (finished.get()) {
                return "任务已结束，无需建群";
            }
            String gate = planGate("create_team 建群");
            if (gate != null) {
                return gate;
            }
            if (!"single".equals(originConv.getType())) {
                return "当前已在群聊中协作，无需再建群";
            }
            if (createdGroupId.get() != null) {
                return "项目群已创建过，请继续在该群里协作";
            }
            List<Agent> picked = new ArrayList<>();
            List<String> invalid = new ArrayList<>();
            for (String raw : members.split("[,，、\\s]+")) {
                String n = raw.trim();
                if (n.isEmpty()) continue;
                team.stream()
                        .filter(a -> a.getName().equals(n))
                        .findFirst()
                        .ifPresentOrElse(picked::add, () -> invalid.add(n));
            }
            if (picked.isEmpty()) {
                String names = team.stream().map(Agent::getName).collect(Collectors.joining("、"));
                String miss = invalid.isEmpty() ? "" : "找不到成员：" + String.join("、", invalid) + "。";
                return miss + "没有有效的成员可选。可用成员：" + (names.isEmpty() ? "（无）" : names);
            }
            List<String> memberIds = new ArrayList<>(picked.stream().map(Agent::getId).toList());
            if (!memberIds.contains(orchestrator.getId())) {
                memberIds.add(orchestrator.getId());
            }
            ConversationDto dto = conversationService.createGroup(
                    originConv.getUserId(), new GroupChatRequest(name.trim(), memberIds, null, orchestrator.getId(), null));
            createdGroupId.set(dto.id());
            executed.set(true);
            // 项目群沿用发起会话的文件授权：群里可见、直接 @ 成员时也能访问同一批目录
            fileGrants.copyGrants(originConv.getId(), dto.id());
            // 项目群也纳入终止注册表：在群里也能终止本次协作
            handle.keys.add(dto.id());
            runs.putIfAbsent(dto.id(), handle);
            // 项目群的工具/审批计数经别名归并到发起会话：begin/finish 只在发起会话，
            // 不登记别名则本轮统计会被静默丢成 0
            roundStats.alias(dto.id(), originConv.getId());
            target.set(conversationService.getEntity(dto.id()));
            support.send(emitter, "conversation_created", dto);
            sendCoordinationForGroup(emitter, "coordination_start", orchestrator, dto.id());
            // 发起单聊的横幅从「执行任务」切到「协调团队」：delegate 在单聊被禁，建群是协作唯一入口
            sendCoordination(emitter, "coordination_start", orchestrator, originConv.getId(), "team");
            // 建群后本次运行升级为团队协作：收尾/终止的日志文案随之切换
            handle.mode = "team";
            String joined = picked.stream().map(Agent::getName).collect(Collectors.joining("、"));
            return "项目群「" + dto.name() + "」已创建，成员：" + joined
                    + "。后续你的安排和委派成员的输出都会展示在该群里，请继续用 delegate 推进任务；"
                    + "完成后调用 finish，总结会先完整公示在本群，再自动发回与用户的单聊。";
        }

        @Tool(name = "add_member", concurrencySafe = false, description =
                "协作中途发现缺少成员时，把一名成员拉进当前项目群参与协作。"
                        + "拉进后立即可用 delegate 给他委派任务；成员名单不限于建群时的 list_team，可以是用户的任何其他智能体")
        public String addMember(
                @ToolParam(name = "member", required = true, description = "要拉入群的成员名称") String member) {
            if (finished.get()) {
                return "任务已结束，不能再拉人进群";
            }
            Conversation conv = target.get();
            if (!"group".equals(conv.getType())) {
                return "项目群尚未创建，请先调用 create_team 建群（或建群时直接在 members 里带上该成员）";
            }
            String name = member == null ? "" : member.trim();
            if (team.stream().anyMatch(a -> a.getName().equals(name))) {
                return "「" + name + "」已经在当前群里，可直接 delegate";
            }
            // 群里没有才能拉：从该用户的全部智能体里按名查找（team 只是当前群成员快照）
            Agent newbie = agents.findByOrderByCreatedAtAsc().stream()
                    .filter(a -> a.getUserId() != null && a.getUserId().equals(originConv.getUserId()))
                    .filter(a -> a.getName().equals(name))
                    .findFirst()
                    .orElse(null);
            if (newbie == null) {
                String names = agents.findByOrderByCreatedAtAsc().stream()
                        .filter(a -> a.getUserId() != null && a.getUserId().equals(originConv.getUserId()))
                        .filter(a -> !a.getId().equals(orchestrator.getId()))
                        .map(Agent::getName)
                        .collect(Collectors.joining("、"));
                return "找不到成员「" + name + "」。可用成员：" + (names.isEmpty() ? "（无）" : names);
            }
            ConversationDto dto = conversationService.addMembers(conv.getId(),
                    new AddMembersRequest(List.of(newbie.getId())));
            team.add(newbie);
            executed.set(true);
            appLogs.record(AppLog.TYPE_COORDINATION, conv.getId(), newbie.getId(),
                    "编排者「" + orchestrator.getName() + "」将「" + newbie.getName() + "」拉进群聊协作");
            saveSystemNote(conv, orchestrator.getName() + "将「" + newbie.getName() + "」拉进了群聊");
            support.sendCrossConversation(emitter, "conversation_updated", conv.getId(), dto);
            String cap = imageTools.hasCapability(newbie)
                    ? "他具备图像生成能力，可委派绘图任务。"
                    : "";
            return "已把「" + newbie.getName() + "」拉进项目群。" + cap
                    + "现在可以直接用 delegate 给他委派任务。";
        }

        /** 系统标注分隔条：落库（不进模型历史）+ 响应流与群观察者双路扇出，前端按消息 id 去重 */
        private void saveSystemNote(Conversation conv, String content) {
            Message m = new Message();
            m.setId(Ids.next());
            m.setConversationId(conv.getId());
            m.setSenderType("system");
            // messages.sender_id 列 NOT NULL，系统标注无发送者，用固定占位
            m.setSenderId("system");
            m.setContent(content);
            m.setType("system");
            m.setCreatedAt(System.currentTimeMillis());
            messages.save(m);
            support.sendCrossConversation(emitter, "system_note", conv.getId(), MessageDto.from(m));
        }

        @Tool(name = "delegate", description =
                "把一个子任务委派给团队成员。只能在群聊（项目群）中调用，单聊里请先 create_team 建群。"
                        + "成员用它自己的人设和模型独立完成任务，"
                        + "他的输出会直接展示在当前协作会话中，完整结果返回给你")
        public String delegate(
                @ToolParam(name = "member", required = true, description = "成员名称，必须来自 list_team 返回的名单") String member,
                @ToolParam(name = "task", required = true, description = "委派给他的完整任务描述，包含必要的上下文和要求") String task) {
            if (finished.get()) {
                return "任务已结束，不再接受新的委派";
            }
            String gate = planGate("delegate 委派成员");
            if (gate != null) {
                return gate;
            }
            Agent targetAgent = team.stream()
                    .filter(a -> a.getName().equals(member))
                    .findFirst()
                    .orElse(null);
            if (targetAgent == null) {
                String names = team.stream().map(Agent::getName).collect(Collectors.joining("、"));
                return "找不到成员「" + member + "」。可用成员：" + (names.isEmpty() ? "（无）" : names);
            }
            // 产品为聊天应用布局：单聊=一对一，协作输出必须留在群里——未建群的单聊一律不允许直派成员
            if ("single".equals(originConv.getType()) && createdGroupId.get() == null) {
                return "当前是单聊，不能在这里委派成员。请先调用 create_team 创建项目群把所需成员拉进群，"
                        + "然后在群里 delegate。";
            }
            executed.set(true);
            delegated.set(true);
            Conversation conv = target.get();
            appLogs.record(AppLog.TYPE_COORDINATION, conv.getId(), targetAgent.getId(),
                    "编排者「" + orchestrator.getName() + "」委派任务给「" + targetAgent.getName() + "」\n" + taskCard(task));
            Optional<ModelPreset> p = support.presetOf(targetAgent);
            if (p.isEmpty() || Str.isBlank(p.get().getApiKey()) || Str.isBlank(p.get().getBaseUrl())) {
                support.persistError(conv, targetAgent, "「" + targetAgent.getName() + "」的模型预设缺失或不完整，无法参与协作");
                support.send(emitter, "reply_error", Map.of(
                        "agentId", targetAgent.getId(),
                        "error", "「" + targetAgent.getName() + "」模型预设未配置完整，已跳过",
                        "conversationId", conv.getId()));
                return "成员「" + targetAgent.getName() + "」的模型预设未配置完整，无法委派给他，请选择其他成员或自己完成。";
            }

            closeSegment();
            Message placeholder = support.saveMessage(conv, targetAgent, "", "text", handle.taskTag);
            support.send(emitter, "reply_start", Map.of(
                    "messageId", placeholder.getId(),
                    "agentId", targetAgent.getId(),
                    "conversationId", conv.getId()));

            TextAccumulator acc = new TextAccumulator();
            StringBuilder memberThinking = new StringBuilder();
            AtomicReference<Msg> result = new AtomicReference<>();
            // 成员的文件工具跟随当前协作会话：建群后用群内授权副本，群里撤销对成员立即生效。
            // 任务触发回合里成员与编排者同策略：按任务配置自动放行/拒绝，不走无人响应的人工审批
            ConversationStreamSupport.TaskTag tag = handle.taskTag;
            boolean memberBackground = tag != null;
            boolean memberFromWechat = tag != null && tag.taskId() == null;
            // 成员审批官条目与工具条目同走这一个缓冲：随轮末 placeholder 一次性落库
            ConversationStreamSupport.WebActivityLog memberTools = new ConversationStreamSupport.WebActivityLog();
            OpRequestSink memberSink = (opType, opTarget, detail, reason) ->
                    approval.approve(emitter, targetAgent, conv.getId(), opType, opTarget, detail, reason,
                            memberBackground, tag != null && tag.autoWrite(), tag != null && tag.autoShell(),
                            tag != null && tag.autoBrowser(), memberTools);
            Toolkit memberToolkit = new Toolkit();
            // 失败结果留痕：幻觉工具名（框架层 "Tool not found"）此前运行日志无记录、活动记录无原因
            java.util.Map<String, String> memberErrTexts = new java.util.concurrent.ConcurrentHashMap<>();
            support.wireToolErrorLog(memberToolkit, memberErrTexts, conv.getId(), targetAgent);
            memberToolkit.registerTool(fileTools.toolsFor(conv.getId(), memberSink));
            fileTools.registerShellTool(memberToolkit, conv::getId, memberSink);
            fileTools.registerDeleteTool(memberToolkit, conv::getId, memberSink);
            // 成员的后台任务工具：任务落在成员所属会话，完成唤醒走同一会话
            bgTools.register(memberToolkit, conv::getId, targetAgent::getId, memberSink);
            new McpServerTools(mcpServers, memberSink).register(memberToolkit);
            imageTools.register(memberToolkit, targetAgent, support.imageListener(emitter, conv::getId, targetAgent));
            // 成员整轮只有一条消息（placeholder）：联网活动与浏览记录收集到局部 log，落库时一次性附着
            ConversationStreamSupport.WebActivityLog memberWeb = new ConversationStreamSupport.WebActivityLog();
            webTools.register(memberToolkit, support.webListener(emitter, conv::getId, targetAgent, memberWeb));
            ConversationStreamSupport.WebActivityLog memberBrowse = new ConversationStreamSupport.WebActivityLog();
            // 微信轮无法弹审批卡片，浏览器操作必然被拒：说了「请勿调用」不如直接不挂工具
            if (!memberFromWechat) {
                browserTools.register(memberToolkit, conv::getId, memberSink,
                        support.browserListener(emitter, conv::getId, targetAgent, memberBrowse));
            }
            // 本机键鼠操控：后台轮无人审批，不挂
            if (!memberBackground) {
                computerTools.register(memberToolkit, conv::getId, memberSink);
            }
            Map<String, Map<String, Object>> memberArgs = new java.util.concurrent.ConcurrentHashMap<>();
            Map<String, StringBuilder> memberArgBuf = new java.util.concurrent.ConcurrentHashMap<>();
            // 委派成员轮的工具日志：与编排者回合同一套观测（只落日志，停滞上限由
            // memberMinutes 的 blockLast 兜底，不接看门狗）
            ConversationStreamSupport.ToolWatch memberWatch = new ConversationStreamSupport.ToolWatch(conv.getId());
            skillTools.register(memberToolkit, targetAgent, memberSink, conv::getId);
            // MCP 服务器工具：调用按服务器弹审批卡；微信轮无人看卡，同浏览器策略直接不挂
            if (!memberFromWechat) {
                java.util.Set<String> usedNames = new java.util.HashSet<>();
                for (String mcpId : mcpServers.connectedEnabledIds()) {
                    mcpServers.registerInto(memberToolkit, usedNames, mcpId, memberSink);
                }
            }
            // 成员的提问不直达用户：先经编排者代答（独立轻量调用），编排者也判断不了再升级弹用户卡片；
            // 后台轮（定时任务/微信）没人在卡片前，不挂。
            // 代答必须用编排者自己的预设（owner 与 preset 成对取同一人，不拿成员的模型发编排者）；
            // 编排者预设不可用时 proxy 恒为 null，问题直接弹用户卡
            Optional<ModelPreset> orchPreset = support.presetOf(orchestrator)
                    .filter(op -> !Str.isBlank(op.getApiKey()) && !Str.isBlank(op.getBaseUrl()));
            if (!memberBackground) {
                askUserTools.register(memberToolkit, emitter, targetAgent, conv::getId,
                        q -> orchPreset.map(op -> askUsers.proxyAnswer(orchestrator, op, conv.getId(), task, q,
                                targetAgent)).orElse(null),
                        orchestrator::getName);
            }
            String memberNote = fileTools.promptNote(conv.getId(), memberBackground, memberFromWechat);
            String memberWsInstruction = fileTools.instructionNote(conv.getId());
            if (!Str.isBlank(memberWsInstruction)) {
                memberNote += "\n\n" + memberWsInstruction;
            }
            // 微信轮浏览器工具未挂，使用说明一并省略
            if (!memberFromWechat) {
                memberNote += "\n\n" + browserTools.promptNote(memberBackground, tag != null && tag.autoBrowser());
            }
            if (!memberBackground) {
                memberNote += "\n\n" + computerTools.promptNote();
            }
            String memberSysPrompt = Str.isBlank(targetAgent.getSystemPrompt())
                    ? memberNote
                    : targetAgent.getSystemPrompt().trim() + "\n\n" + memberNote;
            // MCP 服务器使用说明（有配置说明的服务器才注入）：成员同样要知道各服务器的适用边界
            String memberMcpNotes = mcpServers.usageNotes();
            if (!Str.isBlank(memberMcpNotes)) {
                memberSysPrompt += "\n\n" + memberMcpNotes;
            }
            memberSysPrompt += "\n\n" + support.languageNote();
            memberSysPrompt += "\n\n" + support.ACTION_DISCIPLINE;
            // 委派成员是单占位消息回合、不支持分段：只注入字数引导，不带分隔符教学（切不动会原样漏进正文）
            String memberLengthHint = ConversationStreamSupport.replyLengthHint(targetAgent, false);
            if (!Str.isBlank(memberLengthHint)) {
                memberSysPrompt += "\n\n" + memberLengthHint;
            }
            String memberMemory = memoryService.promptBlock(targetAgent.getId());
            if (!Str.isBlank(memberMemory)) {
                memberSysPrompt += "\n\n" + memberMemory;
            }
            boolean cancelled = false;
            ReActAgent.Builder memberBuilder = ReActAgent.builder()
                    .name(targetAgent.getName())
                    .sysPrompt(memberSysPrompt)
                    .model(modelFactory.create(targetAgent, p.get()))
                    .toolkit(memberToolkit);
            skillSupport.applySkillsFor(conv.getId(), memberBuilder, targetAgent);
            ReActAgent memberAgent = memberBuilder
                    .maxIters(MAX_ITERS)
                    .modelExecutionConfig(ConversationStreamSupport.modelCallExecutionConfig())
                    .toolExecutionConfig(ConversationStreamSupport.toolCallExecutionConfig())
                    .longTermMemory(memoryService.store(targetAgent.getId()))
                    .longTermMemoryMode(LongTermMemoryMode.AGENT_CONTROL)
                    .build();
            handle.running.add(memberAgent);
            // 委派成员的输入是单条任务指令：注入量同样在回合开始时推送（锚点取会话级持久化值——
            // 指示条口径是会话上下文充满度，不被旁路调用的少量注入拉低；成员实测不回写锚点）
            UserMessage taskInput = new UserMessage(task);
            support.sendContextSize(emitter, conv, orchestrator,
                    support.tokenParts(conv.getId(), memberSysPrompt, List.of(taskInput)),
                    ConversationStreamSupport.toolDefsTokens(memberToolkit), null);
            try {
                memberAgent.streamEvents(taskInput)
                        .takeUntilOther(handle.cancelSignal())
                        .doOnNext(ev -> {
                            if (ev.getType() == AgentEventType.TEXT_BLOCK_DELTA) {
                                String d = ((TextBlockDeltaEvent) ev).getDelta();
                                acc.add(TextBlock.builder().text(d).build());
                                support.send(emitter, "delta", Map.of(
                                        "messageId", placeholder.getId(),
                                        "delta", d,
                                        "conversationId", conv.getId()));
                            } else if (ev.getType() == AgentEventType.THINKING_BLOCK_DELTA) {
                                memberThinking.append(((ThinkingBlockDeltaEvent) ev).getDelta());
                                // 被委派成员的思考过程：占位气泡已存在（delegate 时创建），固定带 messageId 进气泡
                                support.send(emitter, "thinking_delta", Map.of(
                                        "agentId", targetAgent.getId(),
                                        "conversationId", conv.getId(),
                                        "messageId", placeholder.getId(),
                                        "delta", ((ThinkingBlockDeltaEvent) ev).getDelta()));
                            } else if (ev.getType() == AgentEventType.TOOL_CALL_START) {
                                ToolCallStartEvent startEv = (ToolCallStartEvent) ev;
                                memberWatch.start(startEv.getToolCallId(), startEv.getToolCallName());
                                String tool = startEv.getToolCallName();
                                if (!ConversationStreamSupport.selfReportedTool(tool)) {
                                    support.toolActivity(emitter, conv.getId(), targetAgent, memberTools, tool, true, null, null, null);
                                }
                            } else if (ev.getType() == AgentEventType.TOOL_RESULT_END) {
                                ToolResultEndEvent end = (ToolResultEndEvent) ev;
                                memberWatch.end(end.getToolCallId(), end.getState(),
                                        ConversationStreamSupport.peekToolError(end.getToolCallId(), memberErrTexts));
                                String tool = end.getToolCallName();
                                if (!ConversationStreamSupport.selfReportedTool(tool)) {
                                    support.toolActivity(emitter, conv.getId(), targetAgent, memberTools, tool, false, end.getState(),
                                            ConversationStreamSupport.mergeAskDigest(tool,
                                                    ConversationStreamSupport.takeToolArgs(end.getToolCallId(),
                                                            memberArgs, memberArgBuf),
                                                    askUsers.pollDigest(conv.getId())),
                                            ConversationStreamSupport.takeToolError(end.getToolCallId(), memberErrTexts));
                                }
                            } else if (ev.getType() == AgentEventType.TOOL_CALL_DELTA
                                    || ev.getType() == AgentEventType.TOOL_CALL_END) {
                                memberWatch.onArgsEvent(ev);
                                ConversationStreamSupport.accumulateToolArgs(ev, memberArgBuf, memberArgs);
                            } else if (ev.getType() == AgentEventType.AGENT_RESULT) {
                                result.set(((AgentResultEvent) ev).getResult());
                            }
                        })
                        .blockLast(Duration.ofMinutes(limitsService.load().memberMinutes()));
            } catch (UncheckedIOException e) {
                throw e;
            } catch (Exception e) {
                boolean timeout = ConversationStreamSupport.isBlockingTimeout(e);
                // 只有 stopRequested 才按用户终止处理（stop() 先置标志位再 interrupt）：
                // 异常链里的 InterruptedException 未必来自用户（框架/传输层超时都可能夹带），
                // 凭它判定曾把成员轮的传输层超时误报成「协作已被用户终止」
                if (handle.stopRequested.get()) {
                    cancelled = true;
                } else if (timeout) {
                    // 单成员轮到点（协作限制 memberMinutes）：明确按超时报，给编排者决策依据；
                    // 日志补全轮次上限与底层异常链，便于核对超时配置
                    support.markError(placeholder, "（执行超时，已中止）",
                            "成员轮次上限 " + limitsService.load().memberMinutes() + " 分钟；"
                                    + ConversationStreamSupport.errorDetail(e));
                    support.send(emitter, "reply_error", Map.of(
                            "messageId", placeholder.getId(),
                            "agentId", targetAgent.getId(),
                            "error", "执行超时，已中止",
                            "conversationId", conv.getId()));
                    return "成员「" + targetAgent.getName() + "」执行超时，请决定下一步。";
                } else {
                    String err = e.getMessage() == null ? e.toString() : e.getMessage();
                    // 消息给用户简短提示，日志补全异常链
                    support.markError(placeholder, "执行失败：" + err,
                            ConversationStreamSupport.errorDetail(e));
                    support.send(emitter, "reply_error", Map.of(
                            "messageId", placeholder.getId(),
                            "agentId", targetAgent.getId(),
                            "error", "执行失败：" + err,
                            "conversationId", conv.getId()));
                    return "成员「" + targetAgent.getName() + "」执行失败（" + err + "），请决定下一步。";
                }
            } finally {
                handle.running.remove(memberAgent);
                memberAgent.close();
            }
            // 用户终止：正常收尾或异常路径都要求 stopRequested 标志位才算数。
            // 保留成员已流出的部分内容，无内容则标记为错误
            if (cancelled || handle.stopRequested.get()) {
                if (!acc.hasContent()) {
                    support.markError(placeholder, "（协作已被用户终止）");
                    support.send(emitter, "reply_error", Map.of(
                            "messageId", placeholder.getId(),
                            "agentId", targetAgent.getId(),
                            "error", "协作已被用户终止",
                            "conversationId", conv.getId()));
                } else {
                    placeholder.setContent(acc.getAccumulated());
                    placeholder.setWebActivity(memberWeb.drainToJson());
                    placeholder.setBrowseActivity(memberBrowse.drainToJson());
                    placeholder.setToolActivity(memberTools.drainToJson());
                    placeholder.setThinking(ConversationStreamSupport.drainThinking(memberThinking));
                    support.persist(placeholder);
                    support.touchConversation(conv, targetAgent, acc.getAccumulated());
                    sendMemberReplyEnd(placeholder, targetAgent, acc.getAccumulated());
                }
                return "协作已被用户终止。";
            }

            String full = result.get() != null && !Str.isBlank(result.get().getTextContent())
                    ? result.get().getTextContent()
                    : acc.getAccumulated();
            if (Str.isBlank(full)) {
                support.markError(placeholder, "（模型未返回内容）");
                support.send(emitter, "reply_error", Map.of(
                        "messageId", placeholder.getId(),
                        "agentId", targetAgent.getId(),
                        "error", "（模型未返回内容）",
                        "conversationId", conv.getId()));
                return "成员「" + targetAgent.getName() + "」没有返回内容，请决定下一步。";
            }
            placeholder.setContent(full);
            placeholder.setWebActivity(memberWeb.drainToJson());
            placeholder.setBrowseActivity(memberBrowse.drainToJson());
            placeholder.setToolActivity(memberTools.drainToJson());
            placeholder.setThinking(ConversationStreamSupport.drainThinking(memberThinking));
            support.persist(placeholder);
            support.touchConversation(conv, targetAgent, full);
            sendMemberReplyEnd(placeholder, targetAgent, full);
            return "成员「" + targetAgent.getName() + "」已完成任务，输出如下：\n\n" + full
                    + "\n\n请继续协调其他成员，或调用 finish 给用户总结。";
        }

        /** 成员回复收尾 SSE：reply_end 附带联网活动（有才带），与 closeSegment 的载荷结构一致 */
        private void sendMemberReplyEnd(Message placeholder, Agent member, String content) {
            Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("messageId", placeholder.getId());
            payload.put("agentId", member.getId());
            payload.put("content", content);
            payload.put("conversationId", target.get().getId());
            List<Map<String, Object>> webActivity =
                    com.guyu.agentteam.common.Json.readWebActivity(placeholder.getWebActivity());
            if (webActivity != null) payload.put("webActivity", webActivity);
            List<Map<String, Object>> browseActivity =
                    com.guyu.agentteam.common.Json.readBrowseActivity(placeholder.getBrowseActivity());
            if (browseActivity != null) payload.put("browseActivity", browseActivity);
            List<Map<String, Object>> toolActivity =
                    com.guyu.agentteam.common.Json.readToolActivity(placeholder.getToolActivity());
            if (toolActivity != null) payload.put("toolActivity", toolActivity);
            if (!Str.isBlank(placeholder.getThinking())) payload.put("thinking", placeholder.getThinking());
            support.send(emitter, "reply_end", payload);
        }

        /**
         * 委派任务卡不再插入消息流（群里只看编排者的自然语言说明与成员输出），
         * 全文并入 TYPE_COORDINATION 运行日志留档，点开日志条目可展开查看。
         */
        private String taskCard(String task) {
            String t = task == null ? "" : task.trim();
            if (t.length() > 2000) {
                t = t.substring(0, 2000) + "\n…（任务卡过长已截断）";
            }
            return t;
        }

        @Tool(name = "finish", description = "任务完成后调用，把给用户的最终总结答复提交出来，结束本次协作。总结会先完整公示在协作群（如有），再发回用户发起请求的会话")
        public String finish(
                @ToolParam(name = "summary", required = true, description = "给用户的最终总结答复") String summary) {
            if (finished.getAndSet(true)) {
                return "任务已结束";
            }
            closeSegment();
            // 先在项目群完整公示总结，再发回发起会话：群里的主持/引导语之后紧接着结论，
            // 不再出现「如下——」悬空、结论只在单聊可见的断裂。
            // 总结消息落库前挂载段间缓冲（思考/工具记录）：模型可能不流式正文、直接 finish 收尾，
            // 缓冲无人承载时残留兜底会补落「仅折叠条」的空气泡——挂到总结消息上记录随正文同气泡展示
            String groupId = createdGroupId.get();
            boolean publicToGroup = groupId != null && !groupId.equals(originConv.getId());
            if (publicToGroup) {
                Conversation group = target.get();
                Message g = support.saveMessage(group, orchestrator, "", "text", handle.taskTag);
                support.send(emitter, "reply_start", Map.of(
                        "messageId", g.getId(),
                        "agentId", orchestrator.getId(),
                        "conversationId", group.getId()));
                g.setContent(summary);
                support.attachSegmentBuffer(g, seg);
                support.persist(g);
                support.touchConversation(group, orchestrator, summary);
                support.send(emitter, "reply_end", summaryPayload(g, group.getId()));
            }
            Message m = support.saveMessage(originConv, orchestrator, "", "text", handle.taskTag);
            support.send(emitter, "reply_start", Map.of(
                    "messageId", m.getId(),
                    "agentId", orchestrator.getId(),
                    "conversationId", originConv.getId()));
            m.setContent(summary);
            // 无独立项目群（直接在群里发起的协作）时总结即群内消息，缓冲同样挂它
            if (!publicToGroup) {
                support.attachSegmentBuffer(m, seg);
            }
            support.persist(m);
            support.touchConversation(originConv, orchestrator, summary);
            support.send(emitter, "reply_end", summaryPayload(m, originConv.getId()));
            return "总结已提交给用户，本次任务结束。";
        }

        /** 总结消息 reply_end 载荷：携带思考/活动字段（与 closeSegment 同口径），前端即时渲染思考条与折叠条 */
        private Map<String, Object> summaryPayload(Message m, String conversationId) {
            Map<String, Object> payload = new java.util.LinkedHashMap<>(Map.of(
                    "messageId", m.getId(),
                    "agentId", orchestrator.getId(),
                    "content", m.getContent(),
                    "conversationId", conversationId));
            java.util.List<Map<String, Object>> web = Json.readWebActivity(m.getWebActivity());
            if (web != null) payload.put("webActivity", web);
            java.util.List<Map<String, Object>> browse = Json.readBrowseActivity(m.getBrowseActivity());
            if (browse != null) payload.put("browseActivity", browse);
            java.util.List<Map<String, Object>> tools = Json.readToolActivity(m.getToolActivity());
            if (tools != null) payload.put("toolActivity", tools);
            if (m.getThinking() != null) payload.put("thinking", m.getThinking());
            return payload;
        }

        /** 结束编排者当前发言段（委派的成员气泡要接在它后面） */
        private void closeSegment() {
            support.closeSegment(emitter, target.get(), orchestrator, seg);
        }
    }
}
