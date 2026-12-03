package com.guyu.agentteam.dto;

/** 计划卡决定：approve 批准 / cancel 取消 */
public record PlanAnswerRequest(String requestId, String decision) {
}
