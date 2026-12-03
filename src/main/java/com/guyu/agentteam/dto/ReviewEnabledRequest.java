package com.guyu.agentteam.dto;

/** 智能审批开关请求：enabled=true 时未经会话授权的受控操作申请先由审批官裁决 */
public record ReviewEnabledRequest(boolean enabled) {
}
