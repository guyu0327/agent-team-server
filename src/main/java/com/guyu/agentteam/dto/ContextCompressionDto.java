package com.guyu.agentteam.dto;

/** 上下文压缩设置：预算（token 口径）。生效预算在运行时按 min(预算, 会话当前模型上下文窗口) 推导，不落库 */
public record ContextCompressionDto(boolean enabled, int budgetChars) {
}
