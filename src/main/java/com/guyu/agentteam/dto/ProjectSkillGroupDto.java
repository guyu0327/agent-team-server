package com.guyu.agentteam.dto;

import java.util.List;

/**
 * 项目技能分组（技能页「项目」视图）：每个绑定会话工作区的目录一组。workspace 为工作区
 * 绝对路径（分组键与悬浮展示），label 为目录名（尾段），conversations 为绑定该工作区的
 * 群聊名称清单，members 为这些群聊的成员智能体并集（含主持人，成员范围配置的候选集），
 * skills 为该工作区 .agents/skills 下的技能（无技能的组也返回，便于引导）。
 */
public record ProjectSkillGroupDto(String workspace, String label,
                                   List<String> conversations, List<AgentRef> members,
                                   List<ProjectSkillDto> skills) {
}
