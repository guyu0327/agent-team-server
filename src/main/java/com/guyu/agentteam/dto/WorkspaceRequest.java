package com.guyu.agentteam.dto;

/** 群聊工作区设置：workspace 为 null/空白清除（回到全局主工作区），为路径则设置/更换 */
public record WorkspaceRequest(String workspace) {
}
