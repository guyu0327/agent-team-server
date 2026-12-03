package com.guyu.agentteam.dto;

/**
 * 技能列表项：agentCount 为绑定了该技能的智能体数量；global 为全局技能（所有智能体可用）；
 * source/sourceLabel 为技能所在扫描根（正本 ~/.agents/skills 或厂商目录）；shadowed 表示
 * 同名技能已被更高优先级根遮蔽（不参与挂载，仅展示提醒）。
 */
public record SkillSummaryDto(String skillId, String name, String description, Long updatedAt, int agentCount,
                              boolean global, String source, String sourceLabel, boolean shadowed) {
}
