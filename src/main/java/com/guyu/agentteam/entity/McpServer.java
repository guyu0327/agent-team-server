package com.guyu.agentteam.entity;

import com.guyu.agentteam.config.DpapiStringConverter;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * MCP 服务器配置：stdio 填 command/args/env，sse / streamable_http 填 url/headers；
 * args 为 JSON 数组文本，env/headers 为 JSON 对象文本（常含令牌，DPAPI 加密落库）。
 */
@Getter
@Setter
@Entity
@Table(name = "mcp_servers")
public class McpServer {

    /** 传输类型：stdio / sse / streamable_http */
    public static final String T_STDIO = "stdio";
    public static final String T_SSE = "sse";
    public static final String T_HTTP = "streamable_http";

    @Id
    private String id;
    private String name;
    private String transport;
    private String command;
    private String args;
    @Convert(converter = DpapiStringConverter.class)
    private String env;
    private String url;
    @Convert(converter = DpapiStringConverter.class)
    private String headers;
    /** 使用说明：挂载该服务器工具的回合注入系统提示（适用边界/用法指引），可为空 */
    private String usageNote;
    private boolean enabled;
    private Long createdAt;
    private Long updatedAt;
}
