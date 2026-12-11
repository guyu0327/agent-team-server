package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.AppLog;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.entity.OperationGrant;
import com.guyu.agentteam.service.tool.ToolResultText;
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
 * 智能审批（审批官）：独立于智能体之外的专门审批模型——不参与对话、无记忆无工具，
 * 除了审批其他一律不参与；通讯录「系统内置」分组可见、可指定专用模型（BuiltinAgentService）。
 * 模型来源：内置 pin 优先；未 pin 时按会话上下文取——单聊取对话智能体的预设，群聊取主导者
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
    private final BuiltinAgentService builtinAgents;

    public SmartReviewService(ConversationRepository conversations, ConversationMemberRepository members,
                              AgentRepository agents, ModelPresetRepository presets, MessageRepository messages,
                              AgentModelFactory modelFactory, ContextCompressionService compression,
                              AppLogService appLogs, BuiltinAgentService builtinAgents) {
        this.conversations = conversations;
        this.members = members;
        this.agents = agents;
        this.presets = presets;
        this.messages = messages;
        this.modelFactory = modelFactory;
        this.compression = compression;
        this.appLogs = appLogs;
        this.builtinAgents = builtinAgents;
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
        // 模型来源：内置「审批官」pin 了专用模型则直接用（合成实例，不依赖会话）；未 pin 走现有借模型逻辑
        Agent modelSource;
        ModelPreset use;
        Optional<ModelPreset> pinned = builtinAgents.pinnedPreset(BuiltinAgentCatalog.REVIEW_OFFICER);
        if (pinned.isPresent()) {
            modelSource = BuiltinAgentCatalog.syntheticAgent(BuiltinAgentCatalog.of(BuiltinAgentCatalog.REVIEW_OFFICER));
            use = pinned.get();
        } else {
            Agent owner = modelOwnerOf(conversationId);
            Optional<ModelPreset> preset = owner == null || owner.getPresetId() == null || owner.getPresetId().isBlank()
                    ? Optional.empty()
                    : presets.findById(owner.getPresetId());
            if (owner == null || preset.isEmpty()) {
                appLogs.record(AppLog.TYPE_SMART_REVIEW, conversationId, requester.getId(),
                        "工具审批器不可用（该会话取不到对话模型预设），按原审批流程处理");
                return null;
            }
            modelSource = owner;
            use = preset.get();
        }
        String ask = buildAsk(conversationId, requester, opType, target, detail, reason);
        try (ReActAgent judge = ReActAgent.builder()
                .name("reviewer")
                .sysPrompt(BuiltinAgentCatalog.REVIEW_OFFICER_PROMPT)
                .model(modelFactory.create(modelSource, use))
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
                    "工具审批器裁决失败（" + ellipsis(msg, 200) + "），按原审批流程处理");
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

    /** 操作类型中文名（裁决输入用；动态 MCP 类型归为一类，不解析具体服务器名） */
    private static String opTypeName(String opType) {
        return OperationGrant.typeName(opType, id -> null);
    }

    private static String ellipsis(String s, int max) {
        return ToolResultText.ellipsis(s == null ? null : s.strip(), max);
    }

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
