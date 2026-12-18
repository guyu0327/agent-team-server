package com.guyu.agentteam.dto;

/**
 * 项目技能列表项（技能页「项目」视图）：一个项目工作区 .agents/skills 下的一个技能。
 * skillId 为工作区编码 ID（ws.<base64url(工作区路径)>.<目录名>），详情/编辑/删除/使用范围
 * 走既有 /api/skills/{skillId} 路由按该 ID 解析；生效与否由详情页 global（开关位）+
 * scopeAgents（选中成员）表达，列表不再展示启用徽标。
 */
public record ProjectSkillDto(String skillId, String dirName, String name, String description,
                              Long updatedAt) {
}
