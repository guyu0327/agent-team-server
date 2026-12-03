package com.guyu.agentteam.dto;

import java.util.List;
import java.util.Map;

/**
 * MCP 服务器新增/编辑请求：stdio 填 command+args（+env），sse / streamable_http 填 url（+headers）；
 * env/headers 传 null 表示保持不变（更新时），传空对象表示清除。
 */
public record McpServerUpsertRequest(String name, String transport, String command,
                                     List<String> args, Map<String, String> env,
                                     String url, Map<String, String> headers,
                                     String usageNote, boolean enabled) {
}
