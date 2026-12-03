package com.guyu.agentteam.dto;

/** 会话分叉请求：uptoMessageId 为空 = 整卷分叉 */
public record ForkRequest(String uptoMessageId) {
}
