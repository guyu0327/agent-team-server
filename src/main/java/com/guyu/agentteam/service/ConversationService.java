package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.Ids;
import com.guyu.agentteam.dto.AddMembersRequest;
import com.guyu.agentteam.dto.ConversationDto;
import com.guyu.agentteam.dto.GroupChatRequest;
import com.guyu.agentteam.dto.MessageDto;
import com.guyu.agentteam.dto.MessagePageDto;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.ConversationFileGrant;
import com.guyu.agentteam.entity.ConversationMember;
import com.guyu.agentteam.entity.ConversationMemberId;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.repository.ConversationFileGrantRepository;
import com.guyu.agentteam.repository.ConversationMemberRepository;
import com.guyu.agentteam.repository.ConversationRepository;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.repository.ModelPresetRepository;
import com.guyu.agentteam.repository.OperationGrantRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);


    public static final String CATEGORY_CHAT = "chat";
    public static final String CATEGORY_TASK = "task";

    /** 会话级推理强度档位白名单（与预设推理强度同一取值集，后端按协议换算思考参数） */
    private static final List<String> SUPPORTED_EFFORTS = List.of("low", "medium", "high", "xhigh", "max");

    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final MessageRepository messages;
    private final AgentRepository agents;
    private final ModelPresetRepository presets;
    private final ConversationFileGrantRepository fileGrants;
    private final OperationGrantRepository operationGrants;
    private final ScheduledTaskService scheduledTasks;
    private final BuiltinAgentService builtinAgents;
    private final ConversationTitleService titleService;
    private final BackgroundTaskManager bgTasks;
    private final com.guyu.agentteam.service.tool.WorkspaceFileTools workspaceTools;

    public ConversationService(ConversationRepository conversations, ConversationMemberRepository members,
                               MessageRepository messages, AgentRepository agents,
                               ModelPresetRepository presets,
                               ConversationFileGrantRepository fileGrants,
                               OperationGrantRepository operationGrants,
                               ScheduledTaskService scheduledTasks, BuiltinAgentService builtinAgents,
                               ConversationTitleService titleService, BackgroundTaskManager bgTasks,
                               com.guyu.agentteam.service.tool.WorkspaceFileTools workspaceTools) {
        this.conversations = conversations;
        this.members = members;
        this.messages = messages;
        this.agents = agents;
        this.presets = presets;
        this.fileGrants = fileGrants;
        this.operationGrants = operationGrants;
        this.scheduledTasks = scheduledTasks;
        this.builtinAgents = builtinAgents;
        this.titleService = titleService;
        this.bgTasks = bgTasks;
        this.workspaceTools = workspaceTools;
    }

    /** 分叉名称的基名：剥掉尾部旧「（分叉…）」后缀；整名就是旧后缀的（早期空名分叉）视为无基名 */
    private static String forkBaseName(String name) {
        String base = name == null ? "" : name.strip();
        base = base.replaceFirst("（分叉[^）]*）$", "");
        if (base.matches("（分叉[^）]*）")) {
            base = "";
        }
        return base;
    }

    /**
     * 下一个可用分叉序号：只统计仍活跃的同源分支标号的 sibling 位（末段），取未占用的最小正整数。
     * 已归档进历史、已物理删除的分支都不占号——「删除会话」实为归档，用户视角里分叉1已不在，
     * 新分叉应重新领 1 号；恢复旧分叉可能同名并列，属可接受边缘情况。
     */
    private int nextForkSeq(String sourceId) {
        Set<Integer> used = new HashSet<>();
        for (Conversation sib : conversations.findByForkedFrom(sourceId)) {
            if (sib.getArchivedAt() != null) {
                continue;
            }
            String lb = sib.getForkLabel();
            if (lb == null || lb.isBlank()) {
                continue;
            }
            try {
                used.add(Integer.parseInt(lb.substring(lb.lastIndexOf('-') + 1)));
            } catch (NumberFormatException ignore) {
                // 非常规标号不参与占号
            }
        }
        int n = 1;
        while (used.contains(n)) {
            n++;
        }
        return n;
    }

    /**
     * 早期版本的分叉没有层级标号（fork_label 为空）：启动时逐层补齐——
     * 父级已有标号或父级是根会话的先按创建顺序发号（根分支 1、2…，分叉的分叉 1-1…），
     * 父级也是待补分叉的留到下一轮，嵌套链多轮收敛；名称同步剥旧后缀补新标号。
     */
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextRefreshedEvent.class)
    public void backfillForkLabels() {
        List<Conversation> pending =
                conversations.findByForkedFromIsNotNullAndForkLabelIsNullOrderByCreatedAtAsc();
        if (pending.isEmpty()) {
            return;
        }
        Map<String, List<Conversation>> bySource = new LinkedHashMap<>();
        for (Conversation f : pending) {
            bySource.computeIfAbsent(f.getForkedFrom(), k -> new ArrayList<>()).add(f);
        }
        boolean changed = true;
        while (changed && !bySource.isEmpty()) {
            changed = false;
            for (Iterator<Map.Entry<String, List<Conversation>>> it = bySource.entrySet().iterator();
                    it.hasNext();) {
                Map.Entry<String, List<Conversation>> entry = it.next();
                Conversation src = conversations.findById(entry.getKey()).orElse(null);
                // 父级也是待补分叉（自身无标号且还有来源）→ 本轮跳过，下一轮补
                boolean parentIsPendingFork = src != null && src.getForkedFrom() != null
                        && src.getForkLabel() == null;
                if (parentIsPendingFork) {
                    continue;
                }
                String parentLabel = src == null ? null
                        : (src.getForkLabel() == null || src.getForkLabel().isBlank()
                                ? null : src.getForkLabel());
                int n = 1;
                for (Conversation f : entry.getValue()) {
                    String label = parentLabel == null ? String.valueOf(n) : parentLabel + "-" + n;
                    f.setForkLabel(label);
                    f.setName(forkBaseName(f.getName()) + "（分叉" + label + "）");
                    conversations.save(f);
                    n++;
                    changed = true;
                }
                it.remove();
            }
        }
        if (!bySource.isEmpty()) {
            log.warn("分叉标号补齐未收敛：残留 {} 组（父链异常）", bySource.size());
        }
    }

    @Transactional(readOnly = true)
    public List<ConversationDto> list(String userId) {
        return conversations.findByUserIdAndCategoryAndArchivedAtIsNullOrderByPinnedDescLastMessageAtDesc(
                        userId, CATEGORY_CHAT).stream()
                .map(this::toDto).toList();
    }

    /** 历史会话列表：按归档时间倒序；普通会话与定时任务归档（category=task）混排，由前端打标签区分；agentId 非空时只回与其绑定的会话 */
    @Transactional(readOnly = true)
    public List<ConversationDto> listArchived(String userId, String agentId) {
        return conversations.findByUserIdAndArchivedAtIsNotNullOrderByArchivedAtDesc(userId).stream()
                .filter(c -> agentId == null || agentId.isBlank() || memberIds(c.getId()).contains(agentId))
                .map(this::toDto).toList();
    }

    @Transactional(readOnly = true)
    public Conversation getEntity(String id) {
        return conversations.findById(id).orElseThrow(() -> ApiException.notFound("会话不存在"));
    }

    @Transactional
    public ConversationDto getOrCreateSingle(String userId, String agentId) {
        if (agentId == null || agentId.isBlank()) {
            throw ApiException.badRequest("缺少 agentId");
        }
        agents.findById(agentId).orElseThrow(() -> ApiException.notFound("智能体不存在"));
        for (Conversation c : conversations.findByUserIdAndTypeAndCategoryAndArchivedAtIsNull(userId, "single", CATEGORY_CHAT)) {
            // 微信通道的单聊属于微信好友会话（桌面只读），不能被桌面「发消息」复用，否则发送被拦
            if ("wechat".equals(c.getChannel())) {
                continue;
            }
            if (memberIds(c.getId()).contains(agentId)) {
                return toDto(c);
            }
        }
        long now = System.currentTimeMillis();
        Conversation c = newConversation(userId, "single", CATEGORY_CHAT, "");
        members.save(new ConversationMember(c.getId(), agentId, now));
        return toDto(c);
    }

    @Transactional
    public ConversationDto createGroup(String userId, GroupChatRequest req) {
        if (req == null || req.memberIds() == null || req.memberIds().isEmpty()) {
            throw ApiException.badRequest("群聊成员不能为空");
        }
        for (String agentId : req.memberIds()) {
            agents.findById(agentId).orElseThrow(() -> ApiException.badRequest("智能体不存在: " + agentId));
        }
        List<String> ids = req.memberIds().stream().distinct().toList();
        long now = System.currentTimeMillis();
        // 会话工作区：建群即指定（可选）。目录校验/创建走沙箱同一守卫（禁安装目录）；
        // 群名未填时以目录名为群名——「工作区即项目」，用户显式填写的名字优先
        String ws = req.workspace() == null || req.workspace().isBlank()
                ? null : workspaceTools.normalizeConversationWorkspace(req.workspace());
        String groupName = req.name() == null ? "" : req.name().trim();
        if (groupName.isEmpty() && ws != null) {
            groupName = java.nio.file.Paths.get(ws).getFileName().toString();
        }
        Conversation c = newConversation(userId, "group", CATEGORY_CHAT, groupName);
        c.setWorkspace(ws);
        c.setChatMode(validateMode(req.chatMode()));
        // 编排者是会话角色：必须在群成员中；不传即未设置（被动模式下全员依次回复，运行时随时可换）
        String hostId = req.hostAgentId() == null || req.hostAgentId().isBlank() ? null : req.hostAgentId().trim();
        if (hostId != null && !ids.contains(hostId)) {
            throw ApiException.badRequest("编排者必须在群成员中");
        }
        c.setHostAgentId(hostId);
        for (String agentId : ids) {
            members.save(new ConversationMember(c.getId(), agentId, now));
        }
        return toDto(c);
    }

    /** 设置/更换群聊编排者（会话角色）：传空串/null 表示清除，回到全员依次回复 */
    @Transactional
    public void setHost(String id, String agentId) {
        Conversation c = getEntity(id);
        if (!"group".equals(c.getType())) {
            throw ApiException.badRequest("仅群聊支持设置编排者");
        }
        String trimmed = agentId == null ? "" : agentId.trim();
        if (!trimmed.isEmpty() && !memberIds(id).contains(trimmed)) {
            throw ApiException.badRequest("编排者必须在群成员中");
        }
        c.setHostAgentId(trimmed.isEmpty() ? null : trimmed);
        c.setUpdatedAt(System.currentTimeMillis());
        conversations.save(c);
    }

    /**
     * 设置/更换/清除群聊工作区：workspace 传 null/空白清除（回到全局主工作区），传路径设置。
     * 仅群聊支持（字段通用，单聊/通道会话没有工作区入口，不开放）。
     * 群名联动：群名未被手动改过（titleCustom=false）时自动替换为目录名——工作区即项目身份；
     * 用户手动改过名的（titleCustom=true）尊重用户命名不再跟随。清除时群名保持现状不回滚。
     */
    @Transactional
    public ConversationDto setWorkspace(String id, String workspace) {
        Conversation c = getEntity(id);
        if (!"group".equals(c.getType())) {
            throw ApiException.badRequest("仅群聊支持设置会话工作区");
        }
        String ws = workspace == null || workspace.isBlank()
                ? null : workspaceTools.normalizeConversationWorkspace(workspace);
        c.setWorkspace(ws);
        if (ws != null && !Boolean.TRUE.equals(c.getTitleCustom())) {
            c.setName(java.nio.file.Paths.get(ws).getFileName().toString());
        }
        c.setUpdatedAt(System.currentTimeMillis());
        conversations.save(c);
        return toDto(c);
    }

    @Transactional
    public void rename(String id, String name) {
        Conversation c = getEntity(id);
        c.setName(name == null ? "" : name.trim());
        // 用户定名：之后的 AI 自动命名不再覆盖（V35 title_custom）
        c.setTitleCustom(true);
        c.setUpdatedAt(System.currentTimeMillis());
        conversations.save(c);
    }

    @Transactional
    public void setPinned(String id, boolean pinned) {
        Conversation c = getEntity(id);
        c.setPinned(pinned);
        c.setUpdatedAt(System.currentTimeMillis());
        conversations.save(c);
    }

    @Transactional
    public void setMode(String id, String mode) {
        Conversation c = getEntity(id);
        if (!"group".equals(c.getType())) {
            throw ApiException.badRequest("仅群聊支持设置聊天模式");
        }
        c.setChatMode(validateMode(mode));
        c.setUpdatedAt(System.currentTimeMillis());
        conversations.save(c);
    }

    /**
     * 会话级模型/推理强度切换（单聊消息页）。modelName 须在主智能体预设的模型列表内，空串清掉回落预设默认、null 不变；
     * reasoningEffort 只认 low/medium/high，空串清掉跟随预设、null 不变。两字段一次只改一个（前端另一个传 null）。
     * 任务类会话（定时任务线程/项目群）不允许切换——那里没有切换入口，写了也是用户看不见的隐形状态
     */
    @Transactional
    public void setModel(String id, String modelName, String reasoningEffort) {
        Conversation c = getEntity(id);
        if (!"single".equals(c.getType())) {
            throw ApiException.badRequest("仅单聊支持切换模型");
        }
        if (CATEGORY_TASK.equals(c.getCategory())) {
            throw ApiException.badRequest("任务会话不支持切换模型");
        }
        if (modelName != null) {
            String picked = modelName.trim();
            if (!picked.isEmpty()) {
                List<String> memberIds = memberIds(id);
                Agent agent = memberIds.isEmpty() ? null : agents.findById(memberIds.get(0)).orElse(null);
                ModelPreset preset = agent == null || agent.getPresetId() == null || agent.getPresetId().isBlank()
                        ? null
                        : presets.findById(agent.getPresetId()).orElse(null);
                if (preset == null || !preset.modelList().contains(picked)) {
                    throw ApiException.badRequest("该模型不在智能体预设的模型列表中");
                }
            }
            c.setModelName(picked.isEmpty() ? null : picked);
        }
        if (reasoningEffort != null) {
            String effort = reasoningEffort.trim();
            if (!effort.isEmpty() && !SUPPORTED_EFFORTS.contains(effort)) {
                throw ApiException.badRequest("不支持的推理强度：" + effort + "，可选 low/medium/high/xhigh/max");
            }
            c.setReasoningEffort(effort.isEmpty() ? null : effort);
        }
        c.setUpdatedAt(System.currentTimeMillis());
        conversations.save(c);
    }

    /** 聊天模式取值校验：null 视为默认 passive */
    private String validateMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return "passive";
        }
        if (!"passive".equals(mode) && !"free".equals(mode)) {
            throw ApiException.badRequest("未知的聊天模式：" + mode);
        }
        return mode;
    }

    @Transactional
    public ConversationDto setPlanConfirm(String id, boolean enabled) {
        Conversation c = getEntity(id);
        c.setPlanConfirm(enabled);
        conversations.save(c);
        return toDto(c);
    }

    /** 智能审批开关：开启时未经会话授权落库的受控操作申请先由审批官裁决（拿不准才弹卡交用户） */
    @Transactional
    public Map<String, Object> setReviewEnabled(String id, boolean enabled) {
        Conversation c = getEntity(id);
        c.setReviewEnabled(enabled);
        conversations.save(c);
        return Map.of("enabled", enabled);
    }

    public boolean reviewEnabled(String id) {
        return conversations.findById(id)
                .map(c -> c.getReviewEnabled() != null && c.getReviewEnabled())
                .orElse(false);
    }

    /**
     * 会话分叉：复制截至指定消息（含）的全部内容为全新活跃会话，原会话不动。
     * uptoMessageId 为空 = 整卷分叉。成员、聊天模式、编排者、文件授权一并继承；
     * 通道会话（微信/QQ）不支持。消息复制保留正文/思考/活动折叠条/引用/附件引用，新 id 新归属。
     */
    @Transactional
    public ConversationDto fork(String id, String uptoMessageId) {
        Conversation src = getEntity(id);
        if (src.getChannel() != null && !src.getChannel().isBlank()) {
            throw ApiException.badRequest("微信/QQ 通道会话不支持分叉");
        }
        long now = System.currentTimeMillis();
        // 层级标号：取未被现存分支占用的最小序号（删除分叉后序号要能复用，按计数递增会撞号）；
        // 分叉的分叉延续父层级（分叉1 → 子 1-1、1-2…）
        int seq = nextForkSeq(src.getId());
        String childLabel = (src.getForkLabel() == null || src.getForkLabel().isBlank())
                ? String.valueOf(seq)
                : src.getForkLabel() + "-" + seq;
        // 名称剥掉源名称已有的「（分叉…）」后缀再追加本层标号，避免「（分叉1）（分叉1-1）」叠罗汉
        Conversation c = baseConversation(src.getUserId(), now, src.getType(),
                src.getCategory() == null ? CATEGORY_CHAT : src.getCategory(),
                forkBaseName(src.getName()) + "（分叉" + childLabel + "）");
        c.setChatMode(src.getChatMode() == null ? "passive" : src.getChatMode());
        c.setHostAgentId(src.getHostAgentId());
        c.setModelName(src.getModelName());
        c.setReasoningEffort(src.getReasoningEffort());
        // 分叉继承工作区：分叉是同一项目历史的副本，文件读写应落在同一目录
        c.setWorkspace(src.getWorkspace());
        c.setPlanConfirm(src.getPlanConfirm());
        c.setReviewEnabled(src.getReviewEnabled());
        c.setForkedFrom(src.getId());
        c.setForkLabel(childLabel);
        // 截止点：指定消息必须属于源会话
        String cutId = null;
        if (uptoMessageId != null && !uptoMessageId.isBlank()) {
            Message cut = messages.findById(uptoMessageId)
                    .filter(m -> m.getConversationId().equals(id))
                    .orElseThrow(() -> ApiException.badRequest("分叉点消息不存在"));
            cutId = cut.getId();
        }
        List<Message> source = messages.findByConversationIdOrderByCreatedAtAsc(id);
        // 按下标定位截止消息：同毫秒落库的消息（saveMessage 均取 currentTimeMillis）按时间戳
        // 比较会越过分叉点被一并复制进分叉
        int cutIndex = Integer.MAX_VALUE;
        if (cutId != null) {
            cutIndex = -1;
            for (int i = 0; i < source.size(); i++) {
                if (cutId.equals(source.get(i).getId())) {
                    cutIndex = i;
                    break;
                }
            }
            if (cutIndex < 0) {
                throw ApiException.badRequest("分叉点消息不存在");
            }
        }
        List<Message> copies = new ArrayList<>();
        Map<String, String> copiedIds = new HashMap<>();
        for (int i = 0; i <= Math.min(cutIndex, source.size() - 1); i++) {
            Message m = source.get(i);
            Message copy = new Message();
            copy.setId(Ids.next());
            copiedIds.put(m.getId(), copy.getId());
            copy.setConversationId(c.getId());
            copy.setSenderType(m.getSenderType());
            copy.setSenderId(m.getSenderId());
            copy.setSenderName(m.getSenderName());
            copy.setSenderRole(m.getSenderRole());
            copy.setContent(m.getContent());
            copy.setType(m.getType());
            copy.setAttachments(m.getAttachments());
            copy.setThinking(m.getThinking());
            copy.setWebActivity(m.getWebActivity());
            copy.setBrowseActivity(m.getBrowseActivity());
            copy.setToolActivity(m.getToolActivity());
            copy.setQuote(m.getQuote());
            copy.setTaskId(m.getTaskId());
            copy.setTaskName(m.getTaskName());
            copy.setCreatedAt(m.getCreatedAt());
            copies.add(copy);
        }
        if (!copies.isEmpty()) {
            Message tail = copies.get(copies.size() - 1);
            c.setLastMessage(tail.getContent() == null ? "" : tail.getContent());
            c.setLastMessageAt(tail.getCreatedAt());
        }
        // 压缩状态继承：摘要照抄、水位重映射到分叉里的新消息 id——否则分叉把全部原始消息按未压缩
        // 计入上下文直接爆表。水位消息不在复制范围（截断分叉切在更早处）时两者都不继承，由分叉自行压缩
        String srcWatermark = src.getDigestWatermark();
        if (srcWatermark != null && !srcWatermark.isBlank()) {
            String mapped = copiedIds.get(srcWatermark);
            if (mapped != null) {
                c.setContextDigest(src.getContextDigest());
                c.setDigestWatermark(mapped);
            }
        }
        for (ConversationMember m : members.findByConversationIdOrderByCreatedAtAsc(id)) {
            members.save(new ConversationMember(c.getId(), m.getAgentId(), now));
        }
        conversations.save(c);
        if (!copies.isEmpty()) {
            messages.saveAll(copies);
        }
        List<ConversationFileGrant> srcGrants = fileGrants.findByConversationIdOrderByGrantedAtAsc(id);
        if (!srcGrants.isEmpty()) {
            fileGrants.saveAll(srcGrants.stream()
                    .map(g -> new ConversationFileGrant(c.getId(), g.getPath(), g.getType(), g.getName(), now))
                    .toList());
        }
        return toDto(c);
    }

    @Transactional
    public ConversationDto markRead(String id) {
        Conversation c = getEntity(id);
        c.setLastReadAt(System.currentTimeMillis());
        conversations.save(c);
        return toDto(c);
    }

    /** 标记未读：lastReadAt 回拨到最后一条非用户消息（AI/外部通道）之前 1ms，派生未读数即 ≥1
     * （同毫秒连发的消息一并计入）；会话还没有 AI/外部消息时无可回拨，原样返回 */
    @Transactional
    public ConversationDto markUnread(String id) {
        Conversation c = getEntity(id);
        messages.findTopByConversationIdAndSenderTypeNotOrderByCreatedAtDescIdDesc(id, "user")
                .ifPresent(m -> c.setLastReadAt(m.getCreatedAt() - 1));
        conversations.save(c);
        return toDto(c);
    }

    @Transactional
    public ConversationDto addMembers(String id, AddMembersRequest req) {
        Conversation c = getEntity(id);
        long now = System.currentTimeMillis();
        List<String> agentIds = req == null || req.agentIds() == null ? List.of() : req.agentIds();
        for (String agentId : agentIds) {
            agents.findById(agentId).orElseThrow(() -> ApiException.badRequest("智能体不存在: " + agentId));
            if (members.findById(new ConversationMemberId(id, agentId)).isEmpty()) {
                members.save(new ConversationMember(id, agentId, now));
            }
        }
        c.setUpdatedAt(now);
        conversations.save(c);
        return toDto(c);
    }

    /**
     * @return deleted=true 表示群成员已清空，会话随之删除
     */
    @Transactional
    public Map<String, Object> removeMember(String id, String agentId) {
        Conversation c = getEntity(id);
        members.findById(new ConversationMemberId(id, agentId)).ifPresent(members::delete);
        // 编排者是会话角色且必须在成员中：被移出即视为未设置，避免悬空
        if (agentId != null && agentId.equals(c.getHostAgentId())) {
            c.setHostAgentId(null);
        }
        c.setUpdatedAt(System.currentTimeMillis());
        conversations.save(c);
        if (memberIds(id).isEmpty()) {
            deleteAll(c);
            return Map.of("deleted", true);
        }
        return Map.of("deleted", false);
    }

    @Transactional
    public void delete(String id) {
        // 会话没了后台任务不挂着：先停运行中任务再删（既定取舍，历史输出文件随删除清理留待后续）
        bgTasks.stopByConversation(id);
        deleteAll(getEntity(id));
    }

    /** 归档到历史会话：空会话直接物理删除，不产生空历史 */
    @Transactional
    public void archive(String id) {
        Conversation c = getEntity(id);
        if (c.getArchivedAt() != null) {
            return;
        }
        bgTasks.stopByConversation(id);
        scheduledTasks.cancelAllForConversation(id);
        if (!messages.existsByConversationId(id)) {
            deleteAll(c);
            return;
        }
        archiveInPlace(c);
    }

    /** 恢复历史会话到消息列表。单聊冲突处理：同智能体已有活跃单聊时，有消息的先归档、空的物理删除（swap） */
    @Transactional
    public ConversationDto restore(String id) {
        Conversation c = getEntity(id);
        if (c.getArchivedAt() == null) {
            return toDto(c);
        }
        // 微信归档不可恢复为聊天：会话与微信绑定一一对应，恢复会产生脱离微信的副本
        if ("wechat".equals(c.getChannel())) {
            throw ApiException.badRequest("微信会话不支持恢复聊天，旧记录仅供留档查看");
        }
        if ("single".equals(c.getType())) {
            String agentId = memberIds(id).isEmpty() ? null : memberIds(id).get(0);
            if (agentId != null) {
                for (Conversation other : conversations.findByUserIdAndTypeAndCategoryAndArchivedAtIsNull(
                        c.getUserId(), "single", CATEGORY_CHAT)) {
                    if (!memberIds(other.getId()).contains(agentId)) {
                        continue;
                    }
                    if (messages.existsByConversationId(other.getId())) {
                        archiveInPlace(other);
                    } else {
                        deleteAll(other);
                    }
                    break;
                }
            }
        }
        c.setArchivedAt(null);
        c.setUpdatedAt(System.currentTimeMillis());
        conversations.save(c);
        return toDto(c);
    }

    /** 归档落库：清置顶、归零未读，members/grants 全不动，恢复后直接可用 */
    private void archiveInPlace(Conversation c) {
        long now = System.currentTimeMillis();
        c.setArchivedAt(now);
        c.setPinned(false);
        c.setLastReadAt(now);
        c.setUpdatedAt(now);
        conversations.save(c);
        // 归档后后台概括主题生成 AI 标题（单聊历史页不再只显示智能体名）；条件不符时内部静默跳过
        titleService.scheduleTitle(c.getId());
    }

    @Transactional
    public void reset(String id) {
        Conversation c = getEntity(id);
        bgTasks.stopByConversation(id);
        messages.deleteByConversationId(id);
        fileGrants.deleteByConversationId(id);
        operationGrants.deleteByConversationId(id);
        long now = System.currentTimeMillis();
        c.setLastMessage("");
        c.setLastMessageAt(null);
        c.setLastReadAt(now);
        c.setUpdatedAt(now);
        // 消息已清空，旧实测锚点失效：不清会顶着压缩前的大数值，指示条永远回不到低位
        c.setLastContextTokens(null);
        // 旧摘要与水位线一并失效：摘要描述的是已删除的历史，不清会永久拼进 system prompt
        // （下轮压缩还会按「已有摘要」把旧摘要滚入新摘要，永久固化），清空会话应从零开始
        c.setContextDigest(null);
        c.setDigestWatermark(null);
        conversations.save(c);
    }

    /** 重置群聊：旧群归档进历史会话，按原名称、成员与聊天模式重建新群并返回 */
    @Transactional
    public ConversationDto resetGroup(String id) {
        Conversation c = getEntity(id);
        if (!"group".equals(c.getType()) || !CATEGORY_CHAT.equals(c.getCategory())) {
            throw ApiException.badRequest("仅普通群聊支持重置");
        }
        String name = c.getName();
        String chatMode = c.getChatMode();
        String hostId = c.getHostAgentId();
        List<String> memberIds = memberIds(id);
        archive(id);
        Conversation fresh = newConversation(c.getUserId(), "group", CATEGORY_CHAT, name);
        fresh.setChatMode(validateMode(chatMode));
        // 编排者仍在新群成员中原样保留
        if (hostId != null && memberIds.contains(hostId)) {
            fresh.setHostAgentId(hostId);
        }
        long now = System.currentTimeMillis();
        for (String agentId : memberIds) {
            members.save(new ConversationMember(fresh.getId(), agentId, now));
        }
        return toDto(fresh);
    }

    /** 单页上限：请求 size+1 条判断 hasMore，避免满页时多一次空请求 */
    private static final int PAGE_MAX = 200;

    @Transactional(readOnly = true)
    public MessagePageDto page(String id, Long before, int limit, String taskId) {
        int size = Math.max(1, Math.min(limit, PAGE_MAX));
        boolean filtered = taskId != null && !taskId.isBlank();
        // 任务线程总览只展示带任务归属的消息：无主的漏标消息（如历史错误提示）不该在任务页出现，
        // 也不该让「按任务筛选后为空、总览却有内容」的自相矛盾观感
        boolean taskThread = "task".equals(getEntity(id).getCategory());
        boolean overview = taskThread && !filtered;
        List<Message> found;
        if (overview) {
            found = before == null
                    ? messages.findByConversationIdAndTaskIdIsNotNullOrderByCreatedAtDesc(id, PageRequest.of(0, size + 1))
                    : messages.findByConversationIdAndTaskIdIsNotNullAndCreatedAtLessThanOrderByCreatedAtDesc(id, before, PageRequest.of(0, size + 1));
        } else {
            found = before == null
                    ? (filtered
                            ? messages.findByConversationIdAndTaskIdOrderByCreatedAtDesc(id, taskId, PageRequest.of(0, size + 1))
                            : messages.findByConversationIdOrderByCreatedAtDesc(id, PageRequest.of(0, size + 1)))
                    : (filtered
                            ? messages.findByConversationIdAndTaskIdAndCreatedAtLessThanOrderByCreatedAtDesc(id, taskId, before, PageRequest.of(0, size + 1))
                            : messages.findByConversationIdAndCreatedAtLessThanOrderByCreatedAtDesc(id, before, PageRequest.of(0, size + 1)));
        }
        boolean hasMore = found.size() > size;
        List<Message> page = hasMore ? found.subList(0, size) : found;
        List<MessageDto> list = new ArrayList<>(page.stream().map(MessageDto::from).toList());
        Collections.reverse(list);
        return new MessagePageDto(list, hasMore);
    }

    public ConversationDto toDto(Conversation c) {
        List<String> ids = memberIds(c.getId());
        String agentId = "single".equals(c.getType()) && !ids.isEmpty() ? ids.get(0) : null;
        long lastRead = c.getLastReadAt() == null ? 0L : c.getLastReadAt();
        long unread = messages.countByConversationIdAndCreatedAtGreaterThanAndSenderTypeNot(c.getId(), lastRead, "user");
        // 分叉来源名（「分叉自 ×××」跳转链接展示用）；仅分叉会话有，列表体量小可接受逐条回查
        String forkSourceName = null;
        if (c.getForkedFrom() != null) {
            forkSourceName = conversations.findById(c.getForkedFrom())
                    .map(p -> p.getName() == null ? "" : p.getName()).orElse(null);
        }
        return new ConversationDto(c.getId(), c.getType(),
                c.getCategory() == null ? CATEGORY_CHAT : c.getCategory(),
                c.getName() == null ? "" : c.getName(), agentId,
                ids, c.getChatMode() == null ? "passive" : c.getChatMode(), c.getHostAgentId(), c.isPinned(),
                c.getLastMessage() == null ? "" : c.getLastMessage(),
                c.getLastMessageAt(), unread, c.getArchivedAt(), c.getChannel(), c.getWechatPeer(), c.getQqPeer(),
                c.getQqKind(), c.getPlanConfirm() == null || c.getPlanConfirm(), c.getForkedFrom(),
                c.getForkLabel(), forkSourceName, c.getModelName(), c.getReasoningEffort(),
                c.getWorkspace() == null || c.getWorkspace().isBlank() ? null : c.getWorkspace());
    }

    private Conversation baseConversation(String userId, long now, String type, String category, String name) {
        Conversation c = new Conversation();
        c.setId(Ids.next());
        c.setUserId(userId);
        c.setType(type);
        c.setCategory(category);
        c.setName(name);
        c.setChatMode("passive");
        c.setPinned(false);
        // 智能审批默认值跟随工具审批器卡片上的全局开关（只影响新会话；已有会话各自保留）
        c.setReviewEnabled(builtinAgents.isDefaultReviewEnabled());
        c.setLastMessage("");
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        return c;
    }

    /** 新建会话并落库：任务会话等外部建群场景复用，其余字段取默认（passive、未置顶、空预览） */
    public Conversation newConversation(String userId, String type, String category, String name) {
        return newConversation(userId, type, category, name, null);
    }

    /** 带来源通道的建会话：微信等外部通道用 channel 标记 */
    public Conversation newConversation(String userId, String type, String category, String name, String channel) {
        Conversation c = baseConversation(userId, System.currentTimeMillis(), type, category, name);
        c.setChannel(channel);
        return conversations.save(c);
    }

    private List<String> memberIds(String conversationId) {
        return members.findByConversationIdOrderByCreatedAtAsc(conversationId).stream()
                .map(ConversationMember::getAgentId).toList();
    }

    private void deleteAll(Conversation c) {
        scheduledTasks.cancelAllForConversation(c.getId());
        bgTasks.purgeByConversation(c.getId());
        messages.deleteByConversationId(c.getId());
        members.deleteByConversationId(c.getId());
        fileGrants.deleteByConversationId(c.getId());
        operationGrants.deleteByConversationId(c.getId());
        conversations.delete(c);
    }
}
