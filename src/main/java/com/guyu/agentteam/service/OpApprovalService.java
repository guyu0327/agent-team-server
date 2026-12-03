package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Ids;
import com.guyu.agentteam.dto.OpGrantDto;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.AppLog;
import com.guyu.agentteam.entity.OperationGrant;
import com.guyu.agentteam.entity.OperationGrantId;
import com.guyu.agentteam.repository.McpServerRepository;
import com.guyu.agentteam.repository.OperationGrantRepository;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 受控操作（write_file/edit_file/execute）的聊天内审批：
 * 智能体调用受控工具时向前端发 op_request 卡片并原地阻塞等待用户决定；
 * 「允许一次」只放行本次调用，「本会话允许」落库后该会话同类操作不再询问，
 * 同时放行该会话同类型的其他待审批请求（前端同步关闭其余卡片）。
 */
@Service
public class OpApprovalService {

    /** 用户未响应的等待上限，超时按未批准处理 */
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(120);
    /** 卡片详情（写入内容/命令文本）最长传输长度，超出截断 */
    private static final int MAX_DETAIL = 4000;

    private final OperationGrantRepository grants;
    private final ConversationStreamSupport support;
    private final AppLogService appLogs;
    private final BrowserSettingsService browserSettings;
    private final RoundStatsService roundStats;
    private final McpServerRepository mcpServers;
    private final SmartReviewService smartReview;

    private final Map<String, PendingRequest> pending = new ConcurrentHashMap<>();

    private static final class PendingRequest {
        final CompletableFuture<String> future = new CompletableFuture<>();
        final String conversationId;
        final String opType;
        final String target;
        final String summary;

        PendingRequest(String conversationId, String opType, String target, String summary) {
            this.conversationId = conversationId;
            this.opType = opType;
            this.target = target;
            this.summary = summary;
        }
    }

    public OpApprovalService(OperationGrantRepository grants, ConversationStreamSupport support,
                             AppLogService appLogs, BrowserSettingsService browserSettings,
                             RoundStatsService roundStats, McpServerRepository mcpServers,
                             SmartReviewService smartReview) {
        this.grants = grants;
        this.support = support;
        this.appLogs = appLogs;
        this.browserSettings = browserSettings;
        this.roundStats = roundStats;
        this.mcpServers = mcpServers;
        this.smartReview = smartReview;
    }

    /** 智能体一次受控工具调用的审批流程：发卡片 → 阻塞等决定 → 是否放行 */
    public boolean approve(SseEmitter emitter, Agent agent, String conversationId,
                           String opType, String target, String detail) {
        return approve(emitter, agent, conversationId, opType, target, detail, null, false, false, false, false, null);
    }

    /**
     * 启动清理存量低频类会话授权：技能/任务/删文件已改为一次一确认，
     * 不清理的话这些授权在弹层里已无开关可看可撤，会变成「看不见的授权」。
     */
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextRefreshedEvent.class)
    @org.springframework.transaction.annotation.Transactional
    public void cleanupRetiredGrants() {
        try {
            int removed = grants.deleteByOpTypeIn(RETIRED_SESSION_GRANT_TYPES);
            if (removed > 0) {
                appLogs.record(AppLog.TYPE_OP_DECISION, null, null,
                        "启动清理 " + removed + " 条低频类会话授权（技能/定时任务/删除文件已改为一次一确认）");
            }
        } catch (Exception e) {
            // 清理失败不拦启动，下次启动重试
        }
    }

    /**
     * 带回合策略的审批：定时任务触发回合是后台自动执行，没人响应审批卡片（等满 120 秒只会白等后拒绝）。
     * backgroundRound=true 时按任务的放行策略直接裁决：已授权（会话授权或任务允许）→ 放行并记
     * 「后台自动放行」日志；任务不允许 → 立即拒绝（不阻塞 120 秒）并记「后台未授权拒绝」日志。
     * 普通聊天回合（backgroundRound=false）行为与旧签名完全一致。
     *
     * @param trail 审批官过程条目缓冲（可空）：智能审批开启时，审批开始/结束以工具调用同形态
     *              展示（实时提示 + 结论随下一条发言消息持久化）；传当前段/轮的工具活动 log 即可
     */
    public boolean approve(SseEmitter emitter, Agent agent, String conversationId,
                           String opType, String target, String detail, String reason,
                           boolean backgroundRound, boolean autoWriteAllowed, boolean autoShellAllowed,
                           boolean autoBrowserAllowed, ConversationStreamSupport.WebActivityLog trail) {
        if (conversationId == null || conversationId.isBlank()) {
            return false;
        }
        if (grants.existsById(new OperationGrantId(conversationId, opType))) {
            return true;
        }
        // 申请理由随卡片与运行日志留痕：用户审批时看得见目的，事后可查「当时 AI 是这么解释的」
        String summary = "「" + agent.getName() + "」请求 " + opType
                + (target == null || target.isBlank() ? "" : " → " + target)
                + (reason == null || reason.isBlank() ? "" : "（理由：" + reason.trim() + "）");
        // 域名白名单是用户的显式预先授权：命中（含子域名）的网页打开不弹卡片、不等后台策略，直接放行
        if (OperationGrant.OP_BROWSER.equals(opType) && browserSettings.isWhitelisted(target)) {
            appLogs.record(AppLog.TYPE_OP_DECISION, conversationId, agent.getId(),
                    "「域名白名单放行」" + summary);
            return true;
        }
        // —— 智能审批：会话开启时，未经授权落库的申请先交审批官（独立审批模型）裁决 ——
        // 排在会话授权落库检查之后：已授权的操作是用户的显式信任清单，直接放行不问审批官；
        // 审批官 allow 放行一次（不落库，每次申请都过审）、deny 拒绝，拿不准/失败/超时返回 null，
        // 落回下方原流程（交互轮弹卡交用户，后台轮按任务级策略）。后台不可逆红线不交给模型：
        // 删文件/删技能/动任务/动 MCP（含外部 MCP 工具）在后台轮仍一律拒绝。
        boolean backgroundRedline = backgroundRound && (opType == null || opType.startsWith("mcp_")
                || REDLINE_BACKGROUND_OPS.contains(opType));
        if (!backgroundRedline && smartReview.enabledFor(conversationId)) {
            // 审批官过程条：与工具调用同形态（start 实时提示，end 结论随下一条发言消息落库展示）
            reviewStart(emitter, agent, conversationId, opType, target);
            long start = System.currentTimeMillis();
            SmartReviewService.Verdict v = smartReview.judge(conversationId, agent, opType, target, detail, reason);
            String costText = (System.currentTimeMillis() - start) / 1000.0 + " 秒";
            String costNote = " · 耗时 " + costText;
            if (v != null) {
                reviewEnd(trail, emitter, agent, conversationId, opType, target,
                        v.allowed(), v.reason(), costText);
                appLogs.record(AppLog.TYPE_SMART_REVIEW, conversationId, agent.getId(),
                        (v.allowed() ? "「审批官放行」" : "「审批官拒绝」") + summary
                                + "（" + v.reason() + costNote + "）");
                if (!v.allowed()) {
                    roundStats.denied(conversationId);
                }
                return v.allowed();
            }
            reviewEnd(trail, emitter, agent, conversationId, opType, target,
                    null, "审批官拿不准或裁决不可用，转交用户判断", costText);
            appLogs.record(AppLog.TYPE_SMART_REVIEW, conversationId, agent.getId(),
                    "「审批官转用户」" + summary + "（拿不准或裁决不可用" + costNote + "）");
        }
        if (backgroundRound) {
            // 外部 MCP 服务器能力是任意远程动作、可能不可逆：后台轮无人看卡，一律不自动放行
            if (opType != null && opType.startsWith("mcp_")) {
                appLogs.record(AppLog.TYPE_OP_DECISION, conversationId, agent.getId(),
                        "「后台未授权拒绝」" + summary + "（MCP 工具不参与后台自动放行）");
                roundStats.denied(conversationId);
                return false;
            }
            boolean allowed = switch (opType) {
                case OperationGrant.OP_SHELL -> autoShellAllowed;
                case OperationGrant.OP_BROWSER -> autoBrowserAllowed;
                // 技能库/定时任务/删文件不在后台自动放行之列：卡片无人看时一律拒绝（不可逆操作应有人在卡片前）
                case OperationGrant.OP_SKILL_INSTALL, OperationGrant.OP_SKILL_UPDATE,
                        OperationGrant.OP_SKILL_DELETE, OperationGrant.OP_TASK_CREATE,
                        OperationGrant.OP_TASK_UPDATE, OperationGrant.OP_TASK_DELETE,
                        OperationGrant.OP_FILE_DELETE -> false;
                default -> autoWriteAllowed;
            };
            appLogs.record(AppLog.TYPE_OP_DECISION, conversationId, agent.getId(),
                    allowed ? "「后台自动放行」" + summary : "「后台未授权拒绝」" + summary
                            + "（可在任务设置中开启对应操作的自动放行）");
            if (!allowed) {
                roundStats.denied(conversationId);
            }
            return allowed;
        }
        String requestId = Ids.next();
        PendingRequest pr = new PendingRequest(conversationId, opType, target, summary);
        pending.put(requestId, pr);
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("requestId", requestId);
            payload.put("conversationId", conversationId);
            payload.put("opType", opType);
            payload.put("agentId", agent.getId());
            payload.put("agentName", agent.getName());
            payload.put("target", target);
            payload.put("detail", truncate(detail));
            // 申请理由单独成字段：前端卡片「理由」区展示，为空不显示
            payload.put("reason", reason == null || reason.isBlank() ? null : truncate(reason.trim()));
            // 等待上限给前端渲染倒计时（超时未响应按拒绝处理）
            payload.put("waitSeconds", WAIT_TIMEOUT.toSeconds());
            support.send(emitter, "op_request", payload);
            appLogs.record(AppLog.TYPE_OP_REQUEST, conversationId, agent.getId(), summary);
            String decision;
            try {
                decision = pr.future.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                decision = null;
            }
            boolean granted = OperationGrant.DECISION_ONCE.equals(decision)
                    || OperationGrant.DECISION_CONVERSATION.equals(decision)
                    || OperationGrant.DECISION_WHITELIST.equals(decision);
            if (!granted) {
                roundStats.denied(conversationId);
            }
            return granted;
        } finally {
            pending.remove(requestId);
        }
    }

    /**
     * 审批卡片回调：once 放行一次；conversation 落库并放行，且放行该会话同类型的其他待审批请求
     * （这些请求早已越过落库检查在原地等待，需逐一唤醒，前端同步关闭其余卡片）；deny 拒绝；
     * whitelist 把目标域名加入全局白名单并放行本次，同会话其他命中该域名的待审批浏览器请求一并放行。
     * 返回 false 表示请求已超时失效。
     */
    public boolean decide(String requestId, String decision) {
        PendingRequest pr = pending.remove(requestId);
        if (pr == null) {
            return false;
        }
        // 低频类（技能/任务/删文件）不支持会话级授权：即使收到「本会话允许」也降级为放行一次（防绕过，卡片本就不给该按钮）
        if (OperationGrant.DECISION_CONVERSATION.equals(decision) && !isSessionGrantable(pr.opType)) {
            decision = OperationGrant.DECISION_ONCE;
        }
        if (OperationGrant.DECISION_CONVERSATION.equals(decision)) {
            grants.save(new OperationGrant(pr.conversationId, pr.opType, System.currentTimeMillis()));
        }
        if (OperationGrant.DECISION_WHITELIST.equals(decision)) {
            String host = BrowserSettingsService.hostOf(pr.target);
            if (host != null) {
                browserSettings.addDomain(host);
            } else {
                // 目标不是可解析的 URL：无从加白，退化为仅放行本次
                decision = OperationGrant.DECISION_ONCE;
            }
        }
        pr.future.complete(decision);
        appLogs.record(AppLog.TYPE_OP_DECISION, pr.conversationId, null,
                "「" + labelOf(decision) + "」" + pr.summary);
        if (OperationGrant.DECISION_CONVERSATION.equals(decision)) {
            for (Map.Entry<String, PendingRequest> e : pending.entrySet()) {
                PendingRequest other = e.getValue();
                if (pr.conversationId.equals(other.conversationId) && pr.opType.equals(other.opType)
                        && pending.remove(e.getKey(), other)) {
                    other.future.complete(decision);
                    appLogs.record(AppLog.TYPE_OP_DECISION, other.conversationId, null,
                            "「" + labelOf(decision) + "」（批量放行）" + other.summary);
                }
            }
        }
        if (OperationGrant.DECISION_WHITELIST.equals(decision)) {
            String host = BrowserSettingsService.hostOf(pr.target);
            for (Map.Entry<String, PendingRequest> e : pending.entrySet()) {
                PendingRequest other = e.getValue();
                String otherHost = other.target == null ? null : BrowserSettingsService.hostOf(other.target);
                if (pr.conversationId.equals(other.conversationId)
                        && OperationGrant.OP_BROWSER.equals(other.opType)
                        && host != null && otherHost != null
                        && (otherHost.equals(host) || otherHost.endsWith("." + host))
                        && pending.remove(e.getKey(), other)) {
                    other.future.complete(decision);
                    appLogs.record(AppLog.TYPE_OP_DECISION, other.conversationId, null,
                            "「" + labelOf(decision) + "」（批量放行）" + other.summary);
                }
            }
        }
        return true;
    }

    /** 终止协作/讨论时唤醒该会话所有待审批请求（按拒绝处理），返回被关闭的 requestId 列表 */
    public List<String> cancelAllForConversation(String conversationId) {
        List<String> cancelled = new ArrayList<>();
        for (Map.Entry<String, PendingRequest> e : pending.entrySet()) {
            PendingRequest pr = e.getValue();
            if (pr.conversationId.equals(conversationId) && pending.remove(e.getKey(), pr)) {
                pr.future.complete(null);
                cancelled.add(e.getKey());
            }
        }
        return cancelled;
    }

    /** 该会话已授予的工具授权清单（供前端「会话授权」弹层展示） */
    public List<OpGrantDto> listGrants(String conversationId) {
        return grants.findByConversationIdOrderByGrantedAtAsc(conversationId).stream()
                .map(OpGrantDto::from)
                .toList();
    }

    /** 手动开启某类工具授权（前端「工具授权」开关打开）：等同审批卡「本会话允许」，落库后同类操作不再弹卡；
     * 仅高频干活类与 MCP 支持——低频类（技能/任务/删文件）返回 false，前端相应没有开关与卡片按钮 */
    public boolean grantDirectly(String conversationId, String opType) {
        if (!isSessionGrantable(opType)) {
            return false;
        }
        if (grants.existsById(new OperationGrantId(conversationId, opType))) {
            return true;
        }
        grants.save(new OperationGrant(conversationId, opType, System.currentTimeMillis()));
        appLogs.record(AppLog.TYPE_OP_DECISION, conversationId, null,
                "「手动授权」" + opTypeName(opType) + "，本会话同类操作自动放行");
        return true;
    }

    /** 低频类操作：一轮对话至多一两次、语义上是一次性重要动作，只认「一次一确认」，不再支持会话级授权 */
    public static final List<String> RETIRED_SESSION_GRANT_TYPES = List.of(
            OperationGrant.OP_SKILL_INSTALL, OperationGrant.OP_SKILL_UPDATE, OperationGrant.OP_SKILL_DELETE,
            OperationGrant.OP_TASK_CREATE, OperationGrant.OP_TASK_UPDATE, OperationGrant.OP_TASK_DELETE,
            OperationGrant.OP_FILE_DELETE,
            OperationGrant.OP_MCP_SERVER_CREATE, OperationGrant.OP_MCP_SERVER_UPDATE,
            OperationGrant.OP_MCP_SERVER_DELETE);

    /**
     * 后台轮不可逆红线：这些操作（连同一切 mcp_ 前缀的外部工具与服务器管理）无人监督时一律拒绝，
     * 即使会话开启了智能审批也不交给审批官裁决——永久性改动的开口子不依赖模型判断。
     */
    private static final Set<String> REDLINE_BACKGROUND_OPS = Set.of(
            OperationGrant.OP_FILE_DELETE, OperationGrant.OP_SKILL_INSTALL, OperationGrant.OP_SKILL_UPDATE,
            OperationGrant.OP_SKILL_DELETE, OperationGrant.OP_TASK_CREATE, OperationGrant.OP_TASK_UPDATE,
            OperationGrant.OP_TASK_DELETE, OperationGrant.OP_MCP_SERVER_CREATE,
            OperationGrant.OP_MCP_SERVER_UPDATE, OperationGrant.OP_MCP_SERVER_DELETE);

    /** 是否支持会话级授权（审批卡给「本会话允许」、弹层给开关）：高频干活类 + 按服务器细分的 MCP */
    private boolean isSessionGrantable(String opType) {
        String t = opType == null ? "" : opType;
        return switch (t) {
            case OperationGrant.OP_WRITE, OperationGrant.OP_EDIT, OperationGrant.OP_SHELL,
                    OperationGrant.OP_BROWSER, OperationGrant.OP_COMPUTER -> true;
            default -> isKnownMcpOp(t);
        };
    }

    /** MCP 按服务器细分授权（mcp_<serverId>）：服务器真实存在才算已知类型，弹层开关才能打开 */
    private boolean isKnownMcpOp(String opType) {
        if (!opType.startsWith("mcp_")) {
            return false;
        }
        try {
            return mcpServers.existsById(opType.substring(4));
        } catch (Exception e) {
            return false;
        }
    }

    /** 撤销该会话某一类工具授权（审批判定每次调用实时查库，撤销即时生效）；返回是否确有此授权 */
    @org.springframework.transaction.annotation.Transactional
    public boolean revokeGrant(String conversationId, String opType) {
        if (!grants.existsById(new OperationGrantId(conversationId, opType))) {
            return false;
        }
        grants.deleteByConversationIdAndOpType(conversationId, opType);
        appLogs.record(AppLog.TYPE_OP_DECISION, conversationId, null,
                "「撤销会话授权」" + opTypeName(opType) + "，此后同类操作恢复弹卡询问");
        return true;
    }

    /** 审批官条目的展示目标：操作类型中文名 + 具体对象（如「写入文件 · D:\note.txt」） */
    private String reviewTarget(String opType, String target) {
        String label = opTypeName(opType);
        return target == null || target.isBlank() ? label : label + " · " + target;
    }

    /** 审批官过程条·开始：复用工具活动的实时提示通道，前端显示「正在智能审批」转圈 */
    private void reviewStart(SseEmitter emitter, Agent agent, String conversationId, String opType, String target) {
        try {
            Map<String, Object> p = new java.util.LinkedHashMap<>();
            p.put("tool", "smart_review");
            p.put("phase", "start");
            p.put("agentId", agent.getId());
            p.put("agentName", agent.getName());
            p.put("conversationId", conversationId);
            p.put("target", reviewTarget(opType, target));
            support.send(emitter, "tool_activity", p);
        } catch (Exception ignored) {
            // 推送失败不影响裁决
        }
    }

    /**
     * 审批官过程条·结束：结论以工具条目同形态实时推送并写进审批缓冲，
     * 随下一条发言消息的 toolActivity 持久化（历史回看可见）。allowed=null 表示转交用户。
     */
    private void reviewEnd(ConversationStreamSupport.WebActivityLog trail, SseEmitter emitter, Agent agent,
                           String conversationId, String opType, String target,
                           Boolean allowed, String reasonText, String costText) {
        String label = reviewTarget(opType, target);
        Map<String, Object> item = new java.util.LinkedHashMap<>();
        item.put("tool", "smart_review");
        item.put("phase", "end");
        item.put("agentId", agent.getId());
        item.put("agentName", agent.getName());
        item.put("conversationId", conversationId);
        if (allowed != null) {
            item.put("ok", allowed);
        }
        item.put("target", label);
        if (reasonText != null && !reasonText.isBlank()) {
            item.put("reasonText", reasonText);
        }
        if (costText != null && !costText.isBlank()) {
            item.put("costText", costText);
        }
        try {
            support.send(emitter, "tool_activity", item);
        } catch (Exception ignored) {
            // 推送失败不影响结论
        }
        if (trail != null) {
            trail.add(item);
        }
    }

    /** opType 中文名（运行日志用；前端展示文案由 i18n 负责）；MCP 动态类型翻译成「MCP·服务器名」 */
    private String opTypeName(String opType) {
        return switch (opType) {
            case OperationGrant.OP_WRITE -> "写入文件";
            case OperationGrant.OP_EDIT -> "修改文件";
            case OperationGrant.OP_SHELL -> "执行终端命令";
            case OperationGrant.OP_BROWSER -> "打开网页";
            case OperationGrant.OP_COMPUTER -> "键鼠操控";
            case OperationGrant.OP_SKILL_INSTALL -> "安装技能";
            case OperationGrant.OP_SKILL_UPDATE -> "修改技能";
            case OperationGrant.OP_SKILL_DELETE -> "删除技能";
            case OperationGrant.OP_TASK_CREATE -> "创建定时任务";
            case OperationGrant.OP_TASK_UPDATE -> "修改定时任务";
            case OperationGrant.OP_TASK_DELETE -> "取消定时任务";
            case OperationGrant.OP_FILE_DELETE -> "删除文件";
            case OperationGrant.OP_MCP_SERVER_CREATE -> "接入 MCP 服务器";
            case OperationGrant.OP_MCP_SERVER_UPDATE -> "修改 MCP 服务器";
            case OperationGrant.OP_MCP_SERVER_DELETE -> "删除 MCP 服务器";
            default -> isKnownMcpOp(opType)
                    ? "MCP·" + mcpServers.findById(opType.substring(4))
                            .map(s -> s.getName()).orElse(opType.substring(4))
                    : opType;
        };
    }

    private static String labelOf(String decision) {
        if (OperationGrant.DECISION_ONCE.equals(decision)) return "允许一次";
        if (OperationGrant.DECISION_CONVERSATION.equals(decision)) return "本会话允许";
        if (OperationGrant.DECISION_WHITELIST.equals(decision)) return "加入白名单";
        return "拒绝";
    }

    private String truncate(String detail) {
        if (detail == null || detail.length() <= MAX_DETAIL) {
            return detail;
        }
        return detail.substring(0, MAX_DETAIL) + "\n…（内容过长已截断）";
    }
}
