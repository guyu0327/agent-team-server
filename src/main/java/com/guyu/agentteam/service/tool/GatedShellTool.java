package com.guyu.agentteam.service.tool;

import com.guyu.agentteam.entity.OperationGrant;
import com.guyu.agentteam.service.AppLogService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.harness.agent.tool.ShellExecuteTool;

import java.util.function.Supplier;

/**
 * execute 工具的审批门控包装：每次调用经 {@link OpRequestSink} 弹审批卡片，
 * 阻塞等待用户决定——批准则委托框架执行（传 null RuntimeContext：LocalFilesystemWithShell
 * 构造时已固定 shellCwd 且未设 NamespaceFactory，执行路径不会解引用该参数），拒绝/超时返回引导文本。
 * 非 0 退出码：模型侧附自纠建议，运行日志叠加全量输出（报错分层）。
 */
public class GatedShellTool {

    /** 未获批准时返回给模型的工具结果 */
    public static final String DENIED =
            "【未获批准】用户没有允许执行这条终端命令，命令未执行。请尊重用户的决定，"
                    + "不要原样重复提交；调整方案后确有必要时可在回复中说明用途，再次发起审批。";

    private final ShellExecuteTool delegate;
    private final Supplier<String> conversationId;
    private final OpRequestSink sink;
    private final AppLogService appLog;

    public GatedShellTool(ShellExecuteTool delegate, Supplier<String> conversationId, OpRequestSink sink,
                          AppLogService appLog) {
        this.delegate = delegate;
        this.conversationId = conversationId;
        this.sink = sink;
        this.appLog = appLog;
    }

    @Tool(description = "Execute a shell command (cmd on Windows). Use for git, npm, build, test, and other "
            + "terminal operations. The first use in a conversation needs user approval via an approval card; "
            + "once allowed for the session, later commands in the same conversation run without asking again. "
            + "Returns combined output and exit code. If a dedicated tool exists (e.g., "
            + "read_file, write_file), you MUST use it instead of shell commands.")
    public String execute(
            @ToolParam(name = "command", description = "Shell command to execute") String command,
            @ToolParam(name = "working_directory", required = false,
                    description = "Working directory (relative to workspace root, optional)") String workingDirectory,
            @ToolParam(name = "timeout", required = false,
                    description = "Timeout in seconds (default: 30)") Integer timeout) {
        if (!sink.request(OperationGrant.OP_SHELL, null, command, null)) {
            return DENIED;
        }
        // 兜底超时：模型未传时给默认 300 秒，显式传值也不超过 1 小时——
        // 防网络下载/安装/服务探活类命令无限挂起把整轮卡死（曾致 uvx 拉包挂 20 分钟直到用户终止）
        int seconds = timeout == null || timeout <= 0 ? 300 : Math.min(timeout, 3600);
        String output = delegate.execute(null, command, workingDirectory, seconds);
        Integer code = ToolResultText.exitCodeOf(output);
        if (code != null && code != 0) {
            try {
                appLog.record("error", conversationId.get(), null,
                        "execute 失败（退出码 " + code + "）：" + command
                                + "\n输出：\n" + ToolResultText.truncate(output, 2000));
            } catch (Exception ignored) {
                // 日志失败不影响工具结果返回
            }
        }
        return ToolResultText.withExitAdvice(output);
    }
}
