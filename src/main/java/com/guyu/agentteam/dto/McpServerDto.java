package com.guyu.agentteam.dto;

import com.guyu.agentteam.entity.McpServer;

import java.util.List;

/**
 * env/headers 是敏感配置（常含令牌），永不回传原文，仅回传 hasEnv/hasHeaders 状态；
 * 更新时传 null 表示保持不变，传空对象表示清除。connected/toolCount/error 是连接实时状态。
 */
public record McpServerDto(String id, String name, String transport, String command,
                           List<String> args, String url, boolean hasEnv, boolean hasHeaders,
                           String usageNote, boolean enabled, boolean connected, int toolCount,
                           List<McpToolInfo> tools, String error) {

    /** 工具清单条目：名称 + 一句话描述（服务器自述，超长截断） */
    public record McpToolInfo(String name, String description) {
    }

    public static McpServerDto of(McpServer s, List<String> args, boolean connected,
                                  int toolCount, List<McpToolInfo> tools, String error) {
        return new McpServerDto(s.getId(), s.getName(), s.getTransport(), s.getCommand(),
                args, s.getUrl(),
                s.getEnv() != null && !s.getEnv().isBlank(),
                s.getHeaders() != null && !s.getHeaders().isBlank(),
                s.getUsageNote(), s.isEnabled(), connected, toolCount, tools, error);
    }
}
