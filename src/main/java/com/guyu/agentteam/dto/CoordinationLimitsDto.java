package com.guyu.agentteam.dto;

/** 回合时长限制（分钟）：协作/单聊/群聊全部回复回合通用 */
public record CoordinationLimitsDto(int overallMinutes, int memberMinutes, int idleMinutes) {
}
