package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.AppLog;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.repository.ConversationMemberRepository;
import com.guyu.agentteam.repository.ConversationRepository;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.repository.ModelPresetRepository;
import com.guyu.agentteam.service.orchestration.AgentModelFactory;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 智能审批（审批官）：独立于智能体之外的专门审批模型——不进通讯录、不参与对话、无记忆无工具，
 * 除了审批其他一律不参与。每次判定按会话上下文取模型：单聊取对话智能体的预设，群聊取主导者
 * （hostAgentId）的预设、无主导者回退第一成员；审批官实例用完即弃（与压缩摘要的
 * context-summarizer 同款范式）。
 * 会话开启智能审批后，未经会话授权落库的受控操作申请先经审批官裁决：合理放行、不合理拒绝，
 * 拿不准（或模型不可用/调用失败/超时）返回 null，由调用方回落原流程——交互轮弹审批卡交用户，
 * 后台轮按任务级自动放行策略。
 */
@Service
public class SmartReviewService {

    /** 裁决调用时长上限：审批卡在工具执行链路上，等待要克制；超时按「拿不准」回落原流程 */
    private static final Duration JUDGE_TIMEOUT = Duration.ofSeconds(60);
    /** 需求上下文的最近文本消息条数与单条截断长度 */
    private static final int CONTEXT_MESSAGES = 12;
    private static final int CONTEXT_MSG_MAX = 500;
    private static final int DETAIL_MAX = 2000;

    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final AgentRepository agents;
    private final ModelPresetRepository presets;
    private final MessageRepository messages;
    private final AgentModelFactory modelFactory;
    private final ContextCompressionService compression;
    private final AppLogService appLogs;

    public SmartReviewService(ConversationRepository conversations, ConversationMemberRepository members,
                              AgentRepository agents, ModelPresetRepository presets, MessageRepository messages,
                              AgentModelFactory modelFactory, ContextCompressionService compression,
                              AppLogService appLogs) {
        this.conversations = conversations;
        this.members = members;
        this.agents = agents;
        this.presets = presets;
        this.messages = messages;
        this.modelFactory = modelFactory;
        this.compression = compression;
        this.appLogs = appLogs;
    }

    /** 裁决结果：allowed=放行与否；reason=一句话依据（运行日志留痕用）。null 返回由调用方回落原流程 */
    public record Verdict(boolean allowed, String reason) {
        static Verdict of(boolean allowed, VerdictData v) {
            String r = v.getReason() == null || v.getReason().isBlank() ? "未说明依据" : v.getReason().trim();
            return new Verdict(allowed, r.length() > 200 ? r.substring(0, 200) + "…" : r);
        }
    }

    /** 会话是否开启智能审批 */
    public boolean enabledFor(String conversationId) {
        return conversations.findById(conversationId)
                .map(c -> c.getReviewEnabled() != null && c.getReviewEnabled())
                .orElse(false);
    }

    /**
     * 审批官裁决一次受控操作申请。返回 null 表示拿不准（uncertain）或审批官不可用
     * （无可用预设/调用失败/超时）——调用方回落原审批流程，两种情况在日志里区分留痕。
     */
    public Verdict judge(String conversationId, Agent requester, String opType, String target,
                         String detail, String reason) {
        Agent owner = modelOwnerOf(conversationId);
        Optional<ModelPreset> preset = owner == null || owner.getPresetId() == null || owner.getPresetId().isBlank()
                ? Optional.empty()
                : presets.findById(owner.getPresetId());
        if (owner == null || preset.isEmpty()) {
            appLogs.record(AppLog.TYPE_SMART_REVIEW, conversationId, requester.getId(),
                    "审批官不可用（该会话取不到对话模型预设），按原审批流程处理");
            return null;
        }
        String ask = buildAsk(conversationId, requester, opType, target, detail, reason);
        try (ReActAgent judge = ReActAgent.builder()
                .name("reviewer")
                .sysPrompt(REVIEWER_PROMPT)
                .model(modelFactory.create(owner, preset.get()))
                .modelExecutionConfig(ConversationStreamSupport.modelCallExecutionConfig())
                .build()) {
            // 纯文本调用 + 结构化输出（合成工具路径，与压缩摘要同款做法，对各类供应商都稳）
            Msg out = judge.call(List.of(new UserMessage(List.of(TextBlock.builder().text(ask).build()))),
                    VerdictData.class).block(JUDGE_TIMEOUT);
            VerdictData v = out == null ? null : out.getStructuredData(VerdictData.class);
            if (v == null || v.getDecision() == null || v.getDecision().isBlank()) {
                return null;
            }
            return switch (v.getDecision().trim().toLowerCase()) {
                case "allow" -> Verdict.of(true, v);
                case "deny" -> Verdict.of(false, v);
                // uncertain 或未知值：交回原流程（交互轮弹卡，后台轮按任务策略）
                default -> null;
            };
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            appLogs.record(AppLog.TYPE_SMART_REVIEW, conversationId, requester.getId(),
                    "审批官裁决失败（" + ellipsis(msg, 200) + "），按原审批流程处理");
            return null;
        }
    }

    /**
     * 审批官的模型归属：群聊取主导者（hostAgentId），无主导者回退第一个成员；
     * 单聊（含任务会话/通道会话）取唯一成员。
     */
    private Agent modelOwnerOf(String conversationId) {
        Conversation c = conversations.findById(conversationId).orElse(null);
        if (c != null && "group".equals(c.getType()) && c.getHostAgentId() != null && !c.getHostAgentId().isBlank()) {
            Optional<Agent> host = agents.findById(c.getHostAgentId());
            if (host.isPresent()) {
                return host.get();
            }
        }
        return members.findByConversationIdOrderByCreatedAtAsc(conversationId).stream()
                .map(m -> agents.findById(m.getAgentId()))
                .flatMap(Optional::stream)
                .findFirst()
                .orElse(null);
    }

    /** 裁决输入拼装：早期摘要（如有）+ 最近记录转写 + 申请五要素 */
    private String buildAsk(String conversationId, Agent requester, String opType, String target,
                            String detail, String reason) {
        StringBuilder ask = new StringBuilder();
        String digest = compression.promptBlock(conversationId);
        if (digest != null) {
            ask.append("【早期历史摘要】\n").append(ellipsis(digest, 2000)).append("\n\n");
        }
        ask.append("【会话近期记录（需求上下文）】\n").append(recentTranscript(conversationId)).append("\n\n");
        ask.append("【受控操作申请】\n")
                .append("申请人：「").append(requester.getName()).append("」\n")
                .append("操作类型：").append(opTypeName(opType)).append("\n");
        if (target != null && !target.isBlank()) {
            ask.append("目标：").append(ellipsis(target.trim(), 500)).append("\n");
        }
        ask.append("内容摘要：\n")
                .append(detail == null || detail.isBlank() ? "（无）" : ellipsis(detail.strip(), DETAIL_MAX))
                .append("\n");
        ask.append("申请理由：").append(reason == null || reason.isBlank() ? "（未提供）" : ellipsis(reason.trim(), 500))
                .append("\n\n");
        ask.append("请结合需求裁决该申请（decision 填 allow/deny/uncertain，reason 一句话说明依据）。");
        return ask.toString();
    }

    /** 最近文本消息的署名转写（含附件路径注记，审批官据此判断操作与素材的关联） */
    private String recentTranscript(String conversationId) {
        List<Message> all = messages.findByConversationIdOrderByCreatedAtAsc(conversationId).stream()
                .filter(m -> "text".equals(m.getType()))
                .toList();
        int from = Math.max(0, all.size() - CONTEXT_MESSAGES);
        Map<String, String> names = compression.memberNames(conversationId);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < all.size(); i++) {
            Message m = all.get(i);
            String speaker = "user".equals(m.getSenderType()) ? "用户" : names.getOrDefault(m.getSenderId(), "成员");
            sb.append(speaker).append("：")
                    .append(ellipsis(m.getContent() == null ? "" : m.getContent().strip(), CONTEXT_MSG_MAX));
            for (Json.Attachment a : Json.readAttachments(m.getAttachments())) {
                sb.append("（附件：").append(a.path()).append("）");
            }
            sb.append("\n");
        }
        if (sb.isEmpty()) {
            sb.append("（暂无记录）");
        }
        return sb.toString();
    }

    /** 操作类型中文名（裁决输入用；动态 MCP 类型归为一类） */
    private static String opTypeName(String opType) {
        if (opType == null) {
            return "未知操作";
        }
        return switch (opType) {
            case "write" -> "写入文件";
            case "edit" -> "修改文件";
            case "shell" -> "执行终端命令";
            case "browser" -> "打开网页";
            case "computer" -> "键鼠操控";
            case "skill_install" -> "安装技能";
            case "skill_update" -> "修改技能";
            case "skill_delete" -> "删除技能";
            case "task_create" -> "创建定时任务";
            case "task_update" -> "修改定时任务";
            case "task_delete" -> "取消定时任务";
            case "file_delete" -> "删除文件";
            case "mcp_server_create" -> "接入 MCP 服务器";
            case "mcp_server_update" -> "修改 MCP 服务器";
            case "mcp_server_delete" -> "删除 MCP 服务器";
            default -> opType.startsWith("mcp_") ? "MCP 工具（外部服务器）" : opType;
        };
    }

    private static String ellipsis(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.strip();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /** 固定人设：审批官只做审批这一件事，判定标准内置、口径稳定 */
    private static final String REVIEWER_PROMPT = """
            你是「审批官」——一个只负责审批的独立角色，不是智能体，不参与对话，唯一职责是裁决智能体发出的受控操作申请。
            你会收到一段会话近期记录（需求上下文）与一条受控操作申请，请结合需求判断该申请是否合理、是否有风险，给出裁决。

            裁决标准：
            1. allow（放行）：申请与当前需求直接相关、目标明确、风险可控，是完成任务的必要或常规步骤。
            2. deny（拒绝）：与需求无关或已明显偏题；目标可疑（系统目录、全局配置、批量/递归删除）；命令含破坏性操作
               （删库、格式化、rm -rf、强制覆盖、把数据发往外部）；明显超出需求范围；申请理由与操作内容对不上。
            3. uncertain（转交用户）：影响面大但与需求相关、需求本身含糊、涉及花钱/对外发布/隐私数据，
               或你在 allow 与 deny 之间难以判断。

            原则：宁可 uncertain 转交用户，也不要错杀正常操作；不可逆操作（删除/覆盖/对外发送）从严把握；
            只依据给到的上下文裁决，不臆测会话里没写的事。只输出裁决本身，不要附加其他内容。
            """;

    /** 审批官的结构化输出：decision=allow/deny/uncertain，reason=一句话依据 */
    public static class VerdictData {
        private String decision;
        private String reason;

        public String getDecision() {
            return decision;
        }

        public void setDecision(String decision) {
            this.decision = decision;
        }

        public String getReason() {
            return reason;
        }

        public void setReason(String reason) {
            this.reason = reason;
        }
    }
}
