package com.guyu.agentteam.service;

import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.AppLog;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.ConversationMember;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.repository.ConversationMemberRepository;
import com.guyu.agentteam.repository.ConversationRepository;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.repository.ModelPresetRepository;
import com.guyu.agentteam.service.orchestration.AgentModelFactory;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.UserMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 会话自动命名：会话归档进历史后，后台取对话记录让模型概括主题作为 AI 标题。
 * 单聊拼成「智能体名 · 主题」、群聊「群名 · 主题」——标题追加在归属名之后而非替换，
 * 历史列表里始终看得出会话属于谁；命名只影响历史列表观感，不改变任何活跃会话。
 * 模型选择：内置「会话命名器」pin 了专用模型则用之，
 * 未 pin 借会话成员的模型（群聊优先编排者）；用户改过名的会话（titleCustom）不再自动覆盖；
 * 任务归档与通道会话（微信/QQ）不参与。失败记运行日志、保持原名，绝不影响归档本身。
 */
@Service
public class ConversationTitleService {

    private static final Logger log = LoggerFactory.getLogger(ConversationTitleService.class);

    /** 归档后延迟起名：给归档事务留出提交时间，后台线程读到的是定稿状态 */
    private static final long DELAY_MS = 2000;
    /** 标题模型调用总时长上限：须盖过 modelCallExecutionConfig 的完整重试链，否则外层先到期 */
    private static final Duration CALL_TIMEOUT = ConversationStreamSupport.MODEL_CALL_TIMEOUT
            .multipliedBy(2).plus(Duration.ofSeconds(30));
    /** 参与命名的最多消息条数与单条截断长度：标题只需主题概貌，无需全文 */
    private static final int MAX_MESSAGES = 40;
    private static final int PER_MESSAGE_MAX = 200;
    /** 单条标题字符上限（模型可能超，硬截断兜底） */
    private static final int TOPIC_MAX = 20;
    /** 群名拼主题后的名称总上限 */
    private static final int NAME_MAX = 50;

    private final ConversationRepository conversations;
    private final MessageRepository messages;
    private final ConversationMemberRepository members;
    private final AgentRepository agents;
    private final ModelPresetRepository presets;
    private final AgentModelFactory modelFactory;
    private final BuiltinAgentService builtinAgents;
    private final AppLogService appLogs;

    /** 单工作线程串行起名：标题生成是低频后台小任务，串行天然限流避免模型调用风暴 */
    private final java.util.concurrent.ExecutorService worker =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "conversation-title");
                t.setDaemon(true);
                return t;
            });

    public ConversationTitleService(ConversationRepository conversations, MessageRepository messages,
                                    ConversationMemberRepository members, AgentRepository agents,
                                    ModelPresetRepository presets, AgentModelFactory modelFactory,
                                    BuiltinAgentService builtinAgents, AppLogService appLogs) {
        this.conversations = conversations;
        this.messages = messages;
        this.members = members;
        this.agents = agents;
        this.presets = presets;
        this.modelFactory = modelFactory;
        this.builtinAgents = builtinAgents;
        this.appLogs = appLogs;
    }

    /** 归档落库后异步起名：已定名（titleCustom）或条件不符时静默跳过 */
    public void scheduleTitle(String conversationId) {
        worker.submit(() -> {
            try {
                Thread.sleep(DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                generate(conversationId, false);
            } catch (Exception e) {
                // 后台任务兜底：任何异常不影响归档流程，只留痕
                log.warn("会话 {} 自动命名异常：{}", conversationId, e.toString(), e);
            }
        });
    }

    /**
     * 手动重新生成（历史会话详情页按钮）：同步执行、绕过已定名标记，返回新名称；
     * 条件不符（消息不足/非聊天归档/无可用模型）返回 null。
     */
    public String regenerate(String conversationId) {
        return generate(conversationId, true);
    }

    /** 命名主体：返回新名称，null=不命名（含失败保原名） */
    private String generate(String id, boolean force) {
        Conversation c = conversations.findById(id).orElse(null);
        if (c == null) {
            return null;
        }
        if (!force) {
            if (c.getArchivedAt() == null) {
                return null; // 只给归档会话起名
            }
            if (Boolean.TRUE.equals(c.getTitleCustom())) {
                return null; // 用户已定名，不覆盖
            }
            if (c.getWorkspace() != null && !c.getWorkspace().isBlank()) {
                return null; // 会话工作区已把群名绑定到目录名（工作区即项目身份），自动命名让位
            }
        }
        if (!ConversationService.CATEGORY_CHAT.equals(c.getCategory())) {
            return null; // 任务归档保持任务名
        }
        if (c.getChannel() != null && !c.getChannel().isBlank()) {
            return null; // 微信/QQ 通道会话有自己的命名规则
        }
        List<Message> texts = messages.findByConversationIdOrderByCreatedAtAsc(id).stream()
                .filter(m -> "text".equals(m.getType()))
                .filter(m -> m.getContent() != null && !m.getContent().isBlank())
                .toList();
        if (texts.size() < 2) {
            return null; // 少于两条有内容的消息没有可概括的主题
        }
        // 模型：内置「会话命名器」pin 了专用模型则用之；否则借成员模型（群聊优先编排者）
        Optional<ModelPreset> pinned = builtinAgents.pinnedPreset(BuiltinAgentCatalog.CONVERSATION_NAMER);
        Agent source;
        ModelPreset preset;
        if (pinned.isPresent()) {
            source = BuiltinAgentCatalog.syntheticAgent(BuiltinAgentCatalog.of(BuiltinAgentCatalog.CONVERSATION_NAMER));
            preset = pinned.get();
        } else {
            source = memberAgent(id, c);
            if (source == null || source.getPresetId() == null || source.getPresetId().isBlank()) {
                return null;
            }
            preset = presets.findById(source.getPresetId()).orElse(null);
            if (preset == null) {
                return null;
            }
        }
        String rawTopic = callModel(id, source, preset, texts);
        String topic = cleanupTopic(rawTopic);
        if (topic.isEmpty()) {
            // 模型可达但没给出可用标题：记原文预览便于排查（异常路径在 callModel 里另有 appLogs）
            String preview = rawTopic == null ? "null"
                    : rawTopic.strip().substring(0, Math.min(120, rawTopic.strip().length()));
            log.warn("会话 {} 命名模型输出清理后为空，原文预览：{}", id, preview);
            return null;
        }
        // 单聊拼智能体名：标题是给历史列表看的，得保留「和谁的会话」这一归属信息
        // （会话实体没有 agentId，单聊成员就是归属智能体，沿用 memberAgent 的成员解析）
        String agentName = "";
        if (!"group".equals(c.getType())) {
            Agent owner = memberAgent(id, c);
            if (owner != null && owner.getName() != null) {
                agentName = owner.getName().strip();
            }
        }
        String name = composeName(c, topic, agentName);
        // 保存前重读最新状态：调度与执行之间用户可能刚改了名，定名后的会话不再覆盖；
        // 手动重新生成（force）是用户的显式动作，不受此保护拦截
        Conversation fresh = conversations.findById(id).orElse(null);
        if (fresh == null || (!force && Boolean.TRUE.equals(fresh.getTitleCustom()))) {
            return null;
        }
        fresh.setName(name);
        // 手动重新生成的结果视为自动名（之后用户仍可改名获得永久保护）
        fresh.setTitleCustom(false);
        fresh.setUpdatedAt(System.currentTimeMillis());
        conversations.save(fresh);
        return name;
    }

    /** 命名用的成员智能体：群聊优先编排者（仍在成员中才有效），其余取第一个成员 */
    private Agent memberAgent(String conversationId, Conversation c) {
        List<String> ids = members.findByConversationIdOrderByCreatedAtAsc(conversationId).stream()
                .map(ConversationMember::getAgentId).toList();
        if (ids.isEmpty()) {
            return null;
        }
        String preferred = c.getHostAgentId();
        if (preferred != null && !preferred.isBlank() && ids.contains(preferred)) {
            return agents.findById(preferred).orElse(null);
        }
        return agents.findById(ids.get(0)).orElse(null);
    }

    /** 一次性模型调用（纯文本输出，不走结构化：同摘要的既有取舍），失败返回 null */
    private String callModel(String conversationId, Agent source, ModelPreset preset, List<Message> texts) {
        List<Message> input = texts.size() > MAX_MESSAGES
                ? texts.subList(texts.size() - MAX_MESSAGES, texts.size()) : texts;
        StringBuilder sb = new StringBuilder();
        for (Message m : input) {
            String content = m.getContent().strip();
            if (content.length() > PER_MESSAGE_MAX) {
                content = content.substring(0, PER_MESSAGE_MAX) + "…";
            }
            String speaker = "user".equals(m.getSenderType()) ? "用户"
                    : (m.getSenderName() == null || m.getSenderName().isBlank() ? "成员" : m.getSenderName());
            sb.append(speaker).append("：").append(content).append("\n");
        }
        try (ReActAgent namer = ReActAgent.builder()
                .name("conversation-namer")
                .sysPrompt(BuiltinAgentCatalog.CONVERSATION_NAMER_PROMPT)
                .model(modelFactory.createUtilityModel(source, preset))
                .modelExecutionConfig(ConversationStreamSupport.modelCallExecutionConfig())
                .build()) {
            io.agentscope.core.message.Msg out = namer
                    .call(List.of(UserMessage.builder().textContent(sb.toString()).build()))
                    .block(CALL_TIMEOUT);
            return out == null ? null : out.getTextContent();
        } catch (Exception e) {
            String reason = ConversationStreamSupport.errorDetail(e);
            appLogs.record(AppLog.TYPE_ERROR, conversationId, null, "会话标题生成失败：" + reason);
            return null;
        }
    }

    /** 标题清理：剥围栏/换行取首行、剥首尾引号与句读、硬截 20 字 */
    private static String cleanupTopic(String raw) {
        if (raw == null) {
            return "";
        }
        String t = raw.strip();
        if (t.startsWith("```")) {
            int first = t.indexOf('\n');
            if (first > 0) {
                t = t.substring(first + 1);
            }
            int last = t.lastIndexOf("```");
            if (last >= 0) {
                t = t.substring(0, last);
            }
            t = t.strip();
        }
        // 多行输出只取首个非空行（模型偶尔附解释）
        for (String line : t.split("\n")) {
            String s = line.strip();
            if (!s.isEmpty()) {
                t = s;
                break;
            }
        }
        // 剥一层成对包裹的引号与首尾句读
        t = t.replaceAll("^[「『“\"']+", "").replaceAll("[」』”\"']+$", "");
        t = t.replaceAll("^[「『“\"'\\s]+|[。．.！!？?；;：:\\s]+$", "");
        if (t.startsWith("标题") && t.length() > 2 && (t.charAt(2) == '：' || t.charAt(2) == ':')) {
            t = t.substring(3).strip();
        }
        if (t.length() > TOPIC_MAX) {
            t = t.substring(0, TOPIC_MAX);
        }
        return t;
    }

    /** 最终名称：单聊「智能体名 · 主题」（空智能体名只用主题，覆盖「（分叉N）」这类占位名）；群聊「原群名 · 主题」，空群名只用主题 */
    private static String composeName(Conversation c, String topic, String agentName) {
        String name;
        if ("group".equals(c.getType())) {
            String base = c.getName() == null ? "" : c.getName().strip();
            name = base.isEmpty() ? topic : base + " · " + topic;
        } else {
            String base = agentName == null ? "" : agentName.strip();
            name = base.isEmpty() ? topic : base + " · " + topic;
        }
        return name.length() > NAME_MAX ? name.substring(0, NAME_MAX) : name;
    }
}
