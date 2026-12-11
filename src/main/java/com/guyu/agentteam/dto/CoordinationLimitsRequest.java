package com.guyu.agentteam.dto;

public record CoordinationLimitsRequest(int overallMinutes, int memberMinutes, int idleMinutes) {
}
