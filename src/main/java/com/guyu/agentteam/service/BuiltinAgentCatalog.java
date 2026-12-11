package com.guyu.agentteam.service;

import com.guyu.agentteam.entity.Agent;

import java.util.List;
import java.util.Set;

/**
 * 系统内置智能体：审批官 / 回复审查器 / 会话压缩器 / 群聊编排器。
 * 名称、描述、提示词、温度在代码内固定（提示词单一来源，各服务从此处引用），
 * 仅模型可由用户指定——未指定（未 pin）时各角色走现有「借会话模型」逻辑，行为零变化。
 * 虚拟角色卡：不进 agents 表，由 BuiltinAgentService 下发、通讯录以固定分组展示。
 */
public final class BuiltinAgentCatalog {

    public static final String REVIEW_OFFICER = "review_officer";
    public static final String REPLY_REVIEWER = "reply_reviewer";
    public static final String CONTEXT_COMPACTOR = "context_compactor";
    public static final String DISCUSSION_MODERATOR = "discussion_moderator";
    public static final String CONVERSATION_NAMER = "conversation_namer";

    /** 用户智能体的保留分组名（通讯录内置分组按界面语言展示为其中之一，防视觉混淆） */
    public static final Set<String> RESERVED_GROUP_NAMES = Set.of("系统内置", "Built-in");

    /** 头像标记值：前端 Avatar 识别后渲染内置统一头像（齿轮 + 对话气泡） */
    public static final String AVATAR = "builtin";

    // —— 各角色提示词（单一来源，迁移自原服务内私有常量，文案一字未改） ——

    /** 工具审批器固定人设：只做审批这一件事，判定标准内置、口径稳定（原 SmartReviewService.REVIEWER_PROMPT） */
    public static final String REVIEW_OFFICER_PROMPT = """
            你是「工具审批器」——一个只负责审批的独立角色，不是智能体，不参与对话，唯一职责是裁决智能体发出的受控操作申请。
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

    /** 「只说不做」反思判定提示词（原 ChatStreamService.PROMISE_REVIEW_PROMPT） */
    public static final String REPLY_REVIEWER_PROMPT =
            "你是回复审查器，判断一段AI回复是否属于「只说不做」：回复明确表示要去做某个需要动手的操作"
                    + "（浏览网页、读写文件、执行命令、搜索、生成图片、发消息等），或叙述自己已经做了这类操作，"
                    + "但按上下文本应实际调用工具完成，而它一条工具都没调就结束了。"
                    + "以下情况不算：直接回答了用户的问题、纯闲聊寒暄、说明自己无法或无需执行的原因、"
                    + "角色扮演的剧情旁白且剧情里没有声称执行现实操作。";

    /** 上下文压缩提示词（原 ContextCompressionService.COMPACTION_PROMPT） */
    public static final String CONTEXT_COMPACTOR_PROMPT = """
            你是会话记录压缩器。你会收到一段聊天记录（可能还附有一份早期历史的旧摘要），\
            请把它们合并压缩成一份完整的摘要，供智能体作为该会话早期上下文使用。

            要求：
            1. 每条要点必须保留发言人（如「用户」「张三」），群聊里成员的发言绝不能混淆归属。
            2. 必须保留：用户的目标与偏好、已做出的决定、承诺要做的事、提到的文件路径与关键数据、
               未完成的任务和待决问题、与图片相关的关键结论。
            3. 区分「说过」与「做过」：发言可能附带「（实际执行：…）」标注，这是系统核实的执行凭证，\
               摘要必须如实保留（谁执行了什么）；没有标注的完成式表述只是口头自述，摘要里不得写成已完成。
            4. 舍弃：寒暄、重复表述、与任务无关的闲聊。
            5. 按主题或时间顺序组织，直接输出摘要正文（可用短行/短列表），不要添加评论或解释，
               不要用代码块包裹，不要输出摘要以外的任何内容。
            """;

    /** 群聊编排器提示词模板（原 orchestratorPrompt 的固定部分；「可选成员：…」由服务按会话动态拼接） */
    public static final String MODERATOR_PROMPT_TEMPLATE =
            "你是群聊的编排器：一个不参与讨论、不出现在群成员名单里的虚拟角色，职责是每轮选出下一位发言人，"
                    + "让讨论既贴合话题走向，又不让任何人被晾在一边。综合两个因素排序："
                    + "一、上下文关联度——被提问、被点名、发言里明确期待回应或能自然接住话头的成员优先；"
                    + "二、发言次数——输入末尾附有各成员发言统计，次数越少越应优先获得机会，"
                    + "关联度相近时把机会让给发言更少的成员；不要让同样两三个人包办整场讨论，也不要选刚发言的成员。"
                    + "speaker 填首选成员名，alternate 填一个不同的备选成员名；"
                    + "只有话题聊尽、最近的话都已回应、再发言只会是客套与重复时，才在 speaker 填 END、alternate 留空；"
                    + "以往讨论中的话题聊完，不代表本轮讨论该结束。";

    /** 会话命名器提示词：概括归档会话的主题作标题（ConversationTitleService） */
    public static final String CONVERSATION_NAMER_PROMPT = """
            你是会话命名器。阅读下面的对话记录，概括这次对话的主题，给出一个不超过 20 个字的标题。
            要求：
            1. 直接输出标题文字：不加引号、句号，不带「标题」等前缀，不附加任何解释。
            2. 标题语言跟随对话内容的主要语言（中文对话给中文标题，英文对话给英文标题）。
            3. 抓住用户真正要做的事或核心话题，不用「对话记录」「闲聊」这类空泛词。
            """;

    public record Role(String roleId, String name, String nameEn, String description, String descriptionEn,
                       String prompt, double temperature) {
    }

    private static final Role REVIEW = new Role(REVIEW_OFFICER, "工具审批器", "Tool Approval Reviewer",
            "智能审批开启后，裁决智能体发出的受控操作申请：与需求相关、风险可控的放行，可疑或破坏性的拒绝，拿不准的转交你。"
                    + "判定默认取当前会话的对话模型，可在此固定专用模型（后台定时任务轮同样生效）。",
            "Judges controlled-operation requests when smart approval is on: allows what is relevant and safe, "
                    + "denies suspicious or destructive ones, and escalates uncertain cases to you. "
                    + "By default it borrows the conversation's chat model; pin a dedicated model here.",
            REVIEW_OFFICER_PROMPT, 0.2);

    private static final Role REPLY = new Role(REPLY_REVIEWER, "回复审查器", "Reply Reviewer",
            "每轮回复结束后判定是否「只说不做」——AI 声称要做或已做却零工具调用时，注入纠正指令重试一轮。"
                    + "判定默认用当轮回复的同一模型，可在此固定专用判定模型（回复模型可以随便换便宜的）。",
            "After each reply, decides whether it is all talk and no action; if so, a correction round is injected. "
                    + "By default it uses the replying agent's own model; pin a dedicated model here.",
            REPLY_REVIEWER_PROMPT, 0.2);

    private static final Role COMPACT = new Role(CONTEXT_COMPACTOR, "会话压缩器", "Context Compactor",
            "上下文接近预算时，在后台把较旧的消息滚入摘要供后续轮次作早期上下文。压缩强制常开，"
                    + "摘要默认用当轮回复智能体的模型，可在此固定专用模型（选便宜的长文本模型可省不少开销）。",
            "When the context nears its budget, older messages are rolled into a summary in the background. "
                    + "By default the summarizer borrows the replying agent's model; pin a dedicated model here.",
            CONTEXT_COMPACTOR_PROMPT, 0.3);

    private static final Role MODERATOR = new Role(DISCUSSION_MODERATOR, "群聊编排器", "Discussion Moderator",
            "群聊自由讨论模式下逐轮选出下一位发言人并判断讨论是否结束，调度发言节奏。"
                    + "默认用指挥的模型（无指挥回退第一个成员），可在此固定调度模型。",
            "In free-discussion group chats, picks the next speaker each round and decides when the discussion ends. "
                    + "By default it borrows the host agent's model; pin a dedicated model here.",
            MODERATOR_PROMPT_TEMPLATE, 0.5);

    private static final Role NAMER = new Role(CONVERSATION_NAMER, "会话命名器", "Conversation Namer",
            "会话归档进历史后，在后台概括对话主题生成 AI 标题。命名默认借用会话成员的模型，"
                    + "可在此固定专用模型（标题这种小活儿配个便宜模型很划算）。",
            "After a conversation is archived, summarizes its topic into an AI title in the background. "
                    + "By default it borrows a member's model; pin a dedicated model here.",
            CONVERSATION_NAMER_PROMPT, 0.3);

    private static final List<Role> ROLES = List.of(REVIEW, REPLY, COMPACT, MODERATOR, NAMER);

    public static List<Role> all() {
        return ROLES;
    }

    public static Role of(String roleId) {
        return ROLES.stream().filter(r -> r.roleId().equals(roleId)).findFirst().orElse(null);
    }

    public static boolean isRole(String roleId) {
        return of(roleId) != null;
    }

    /** 合成智能体实例：仅供 AgentModelFactory 取温度等（内置角色无实体，id 带固定前缀） */
    public static Agent syntheticAgent(Role role) {
        Agent a = new Agent();
        a.setId("builtin:" + role.roleId());
        a.setName(role.name());
        a.setTemperature(role.temperature());
        return a;
    }
}
