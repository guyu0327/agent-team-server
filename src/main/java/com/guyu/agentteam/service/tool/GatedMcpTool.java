package com.guyu.agentteam.service.tool;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpTool;
import io.modelcontextprotocol.spec.McpSchema;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * MCP 工具的审批门控包装：外部服务器的能力对会话而言是任意远程动作，与 shell 同级对待——
 * 首次调用弹审批卡（opType 按 MCP 服务器细分），批准后委托框架客户端调用，拒绝/超时返回引导文本。
 * 实现框架 AgentTool 接口（而非继承 McpTool），工具名加服务器前缀防跨服务器重名。
 */
public class GatedMcpTool implements AgentTool {

    /** 未获批准时返回给模型的工具结果 */
    public static final String DENIED =
            "【未获批准】用户没有允许调用这个 MCP 工具，调用未执行。请尊重用户的决定，"
                    + "不要原样重复提交；调整方案后确有必要时可在回复中说明用途，再次发起审批。";

    /** 单次 MCP 工具调用时长上限 */
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(120);

    private final McpClientWrapper client;
    private final McpSchema.Tool tool;
    private final String registeredName;
    private final String serverDisplayName;
    private final String opType;
    private final OpRequestSink sink;

    public GatedMcpTool(McpClientWrapper client, McpSchema.Tool tool, String registeredName,
                        String serverDisplayName, String opType, OpRequestSink sink) {
        this.client = client;
        this.tool = tool;
        this.registeredName = registeredName;
        this.serverDisplayName = serverDisplayName;
        this.opType = opType;
        this.sink = sink;
    }

    @Override
    public String getName() {
        return registeredName;
    }

    @Override
    public String getDescription() {
        String desc = tool.description() == null || tool.description().isBlank()
                ? tool.name() : tool.description().strip();
        return "【" + serverDisplayName + "】" + desc;
    }

    @Override
    public Map<String, Object> getParameters() {
        return McpTool.convertMcpSchemaToParameters(tool.inputSchema(), null);
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        Map<String, Object> input = param.getInput();
        if (!sink.request(opType, serverDisplayName + " / " + tool.name(), brief(input), null)) {
            return Mono.just(ToolResultBlock.text(DENIED));
        }
        return Mono.fromCallable(() -> invoke(input))
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(CALL_TIMEOUT)
                .onErrorResume(e -> Mono.just(ToolResultBlock.error(
                        "【MCP 调用失败】" + e.getClass().getSimpleName() + ": " + e.getMessage())));
    }

    /** 同步调用 MCP 服务器并把结果压平为文本（非文本内容以占位说明呈现） */
    private ToolResultBlock invoke(Map<String, Object> input) throws Exception {
        McpSchema.CallToolResult result = client.callTool(tool.name(), input == null ? Map.of() : input)
                .timeout(CALL_TIMEOUT)
                .block(CALL_TIMEOUT);
        if (result == null) {
            return ToolResultBlock.error("【MCP 调用失败】服务器无响应");
        }
        StringBuilder sb = new StringBuilder();
        List<McpSchema.Content> contents = result.content() == null ? List.of() : result.content();
        for (McpSchema.Content c : contents) {
            if (c instanceof McpSchema.TextContent t) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(t.text());
            } else if (!sb.isEmpty() || contents.size() > 1) {
                sb.append('\n').append('[').append(c.getClass().getSimpleName()).append(']');
            } else {
                sb.append('[').append(c.getClass().getSimpleName()).append(']');
            }
        }
        String text = sb.toString();
        if (text.isBlank()) {
            text = "（工具执行完成，无文本输出）";
        }
        return Boolean.TRUE.equals(result.isError())
                ? ToolResultBlock.error(text)
                : ToolResultBlock.text(text);
    }

    /** 参数摘要：审批卡片详情用，字符串化后截断 */
    private String brief(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String raw = input.toString();
        return raw.length() > 200 ? raw.substring(0, 200) + "…" : raw;
    }
}
