package com.guyu.agentteam.dto;

/** 智能体轻引用（id + 展示名）：工作区技能的成员范围配置用，避免前端再拼装名称 */
public record AgentRef(String id, String name) {
}
