package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.CurrentUser;
import com.guyu.agentteam.common.Ids;
import com.guyu.agentteam.dto.AgentDto;
import com.guyu.agentteam.dto.AgentUpsertRequest;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.ConversationMember;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.repository.ConversationMemberRepository;
import com.guyu.agentteam.repository.ConversationRepository;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.repository.AgentMemoryRepository;
import com.guyu.agentteam.repository.ModelPresetRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class AgentService {

    private final AgentRepository agents;
    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final MessageRepository messages;
    private final ModelPresetRepository presets;
    private final AgentMemoryRepository agentMemories;
    private final ScheduledTaskService scheduledTasks;
    private final ConversationService conversationService;

    public AgentService(AgentRepository agents, ConversationRepository conversations,
                        ConversationMemberRepository members, MessageRepository messages,
                        ModelPresetRepository presets, AgentMemoryRepository agentMemories,
                        ScheduledTaskService scheduledTasks, ConversationService conversationService) {
        this.agents = agents;
        this.conversations = conversations;
        this.members = members;
        this.messages = messages;
        this.presets = presets;
        this.agentMemories = agentMemories;
        this.scheduledTasks = scheduledTasks;
        this.conversationService = conversationService;
    }

    @Transactional(readOnly = true)
    public List<AgentDto> list() {
        return agents.findByOrderByCreatedAtAsc().stream().map(AgentDto::from).toList();
    }

    @Transactional
    public AgentDto create(AgentUpsertRequest req) {
        validate(req);
        long now = System.currentTimeMillis();
        Agent a = new Agent();
        a.setId(Ids.next());
        a.setUserId(CurrentUser.ID);
        apply(a, req, true);
        a.setCreatedAt(now);
        a.setUpdatedAt(now);
        agents.save(a);
        return AgentDto.from(a);
    }

    @Transactional
    public AgentDto update(String id, AgentUpsertRequest req) {
        validate(req);
        Agent a = find(id);
        apply(a, req, false);
        a.setUpdatedAt(System.currentTimeMillis());
        agents.save(a);
        return AgentDto.from(a);
    }

    /**
     * 级联清理：单聊会话整个删除；群聊移除该成员，剩余成员不足 2 人（含空群）则整群解散（含聊天记录）。
     *
     * @return 因成员不足而解散的群聊名，供前端 toast 提示用户
     */
    @Transactional
    public List<String> delete(String id) {
        Agent a = find(id);
        List<String> dissolved = new ArrayList<>();
        for (ConversationMember m : members.findByAgentId(id)) {
            Conversation conv = conversations.findById(m.getConversationId()).orElse(null);
            if (conv == null) {
                continue;
            }
            if ("single".equals(conv.getType())) {
                deleteConversation(conv);
            } else {
                members.delete(m);
                // 编排者是会话角色且必须在成员中：被删成员若正任编排者，一并清空
                if (id.equals(conv.getHostAgentId())) {
                    conv.setHostAgentId(null);
                    conversations.save(conv);
                }
                if (members.findByConversationIdOrderByCreatedAtAsc(conv.getId()).size() < 2) {
                    // 剩 1 人（或空群）无法再成群：整群解散，群名留给前端提示
                    dissolved.add(conv.getName());
                    deleteConversation(conv);
                }
            }
        }
        agents.delete(a);
        agentMemories.deleteAllByAgent(id);
        // 名下定时任务级联取消：否则被删的编排者名下协作任务还会到点触发
        scheduledTasks.cancelAllForOwner(id);
        return dissolved;
    }

    private Agent find(String id) {
        return agents.findById(id).orElseThrow(() -> ApiException.notFound("智能体不存在"));
    }

    /**
     * 删除前影响面：该智能体仍在场的单聊/群聊数量，以及删除后成员将不足 2 人的群聊名单
     * （这些群会随删除一并解散，含聊天记录），前端据此在确认框提示删除后果。
     */
    public Map<String, Object> usage(String id) {
        find(id);
        long singles = 0;
        long groups = 0;
        List<String> dissolves = new ArrayList<>();
        for (ConversationMember m : members.findByAgentId(id)) {
            Conversation conv = conversations.findById(m.getConversationId()).orElse(null);
            if (conv == null) {
                continue;
            }
            if ("single".equals(conv.getType())) {
                singles++;
            } else if ("group".equals(conv.getType())) {
                groups++;
                // 本人是成员：删后剩 = 群人数 - 1，< 2 即群人数 ≤ 2，删除即解散
                if (members.findByConversationIdOrderByCreatedAtAsc(conv.getId()).size() <= 2) {
                    dissolves.add(conv.getName());
                }
            }
        }
        Map<String, Object> result = new HashMap<>();
        result.put("singles", singles);
        result.put("groups", groups);
        result.put("dissolves", dissolves);
        return result;
    }

    private void validate(AgentUpsertRequest req) {
        if (req == null || req.name() == null || req.name().isBlank()) {
            throw ApiException.badRequest("智能体名称不能为空");
        }
        // 「系统内置」是内置智能体（审批官/回复审查器/会话压缩器/群聊编排器）的固定分组，普通智能体不可占用
        if (req.groupName() != null
                && BuiltinAgentCatalog.RESERVED_GROUP_NAMES.contains(req.groupName().trim())) {
            throw ApiException.badRequest("「" + req.groupName().trim() + "」是系统内置智能体的保留分组名，请换一个分组");
        }
        if (req.presetId() == null || req.presetId().isBlank()) {
            throw ApiException.badRequest("请选择模型预设");
        }
        if (!presets.existsById(req.presetId())) {
            throw ApiException.badRequest("模型预设不存在");
        }
        if (req.imagePresetId() != null && !req.imagePresetId().isBlank()) {
            ModelPreset image = presets.findById(req.imagePresetId())
                    .orElseThrow(() -> ApiException.badRequest("图像预设不存在"));
            if (ModelPresetService.isChatProtocol(image.getProtocol())) {
                throw ApiException.badRequest("图像预设必须是文生图类型，不能选择对话预设");
            }
        }
    }

    private void apply(Agent a, AgentUpsertRequest req, boolean isCreate) {
        a.setName(req.name().trim());
        a.setAvatar(req.avatar() == null ? "" : req.avatar());
        a.setGroupName(req.groupName() == null ? "" : req.groupName().trim());
        a.setDescription(req.description() == null ? "" : req.description());
        a.setPresetId(req.presetId());
        a.setImagePresetId(req.imagePresetId() == null || req.imagePresetId().isBlank() ? null : req.imagePresetId());
        a.setSystemPrompt(req.systemPrompt() == null ? "" : req.systemPrompt());
        a.setTemperature(req.temperature() == null ? 0.7 : req.temperature());
        a.setReplyMinChars(req.replyMinChars() == null ? 0 : Math.max(0, req.replyMinChars()));
        a.setReplyMaxChars(req.replyMaxChars() == null ? 120 : req.replyMaxChars());
        a.setSkillIds(req.skillIds() == null ? ""
                : req.skillIds().stream().map(String::trim).filter(s -> !s.isEmpty()).distinct()
                        .collect(Collectors.joining(",")));
    }

    private void deleteConversation(Conversation conv) {
        // 走统一删除口径：连带清理文件授权、操作授权并取消名下定时任务（原先只删消息/成员，
        // 留下孤儿授权行，名下任务要等下次到点 fire 的兜底删除才自愈）
        conversationService.delete(conv.getId());
    }
}
