package com.guyu.agentteam.dto;

import java.util.List;

/**
 * 技能详情：content 为剥掉 frontmatter 的 Markdown 正文；global 为全局技能（所有智能体可用）；
 * dir 为技能目录绝对路径（前端「打开资源管理器」用）；resources 为辅助文件相对路径清单（不含 SKILL.md/scope.json）；
 * source/sourceLabel 为技能所在扫描根。工作区技能额外带 members（绑定该工作区的群聊成员并集，
 * 可配置谁能用）与 scopeAgents（成员白名单，空 = 全体成员可用）；用户级技能两者为 null。
 */
public record SkillDetailDto(String skillId, String name, String description, String content, Long updatedAt,
                             boolean global, String dir, List<String> resources,
                             String source, String sourceLabel,
                             List<AgentRef> members, List<String> scopeAgents) {
}
