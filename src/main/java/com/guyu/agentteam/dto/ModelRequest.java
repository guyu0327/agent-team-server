package com.guyu.agentteam.dto;

/**
 * 会话级模型/推理强度切换请求：modelName 传预设内模型 ID，空串清掉切回预设默认、null 保持不变；
 * reasoningEffort 传 low/medium/high，空串清掉跟随预设、null 保持不变（前端只改一个字段时另一个不传）。
 */
public record ModelRequest(String modelName, String reasoningEffort) {
}
