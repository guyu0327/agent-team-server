package com.guyu.agentteam.service.tool;

import com.guyu.agentteam.entity.BackgroundTask;
import com.guyu.agentteam.entity.OperationGrant;
import com.guyu.agentteam.service.BackgroundTaskManager;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import org.springframework.stereotype.Service;

import java.util.function.Supplier;

/**
 * 后台任务工具组：长命令/永不退出命令放会话后台跑，不占工具回合。
 * run_in_background 走与 execute 相同的 shell 审批（OP_SHELL）；stop/read/list 是已启动任务的
 * 管理动作免批（终止自己会话内启动的进程是同一操作的收尾，不再走一遍审批）。
 * 完成唤醒由 {@link BackgroundTaskManager} 负责：自然退出即自动触发一轮汇报，模型无需轮询。
 */
@Service
public class BackgroundTaskTools {

    private final BackgroundTaskManager manager;

    public BackgroundTaskTools(BackgroundTaskManager manager) {
        this.manager = manager;
    }

    public void register(Toolkit toolkit, Supplier<String> conversationId, Supplier<String> agentId,
                         OpRequestSink sink) {
        toolkit.registerTool(new Instance(manager, conversationId, agentId, sink));
    }

    private static class Instance {

        private final BackgroundTaskManager manager;
        private final Supplier<String> conversationId;
        private final Supplier<String> agentId;
        private final OpRequestSink sink;

        Instance(BackgroundTaskManager manager, Supplier<String> conversationId,
                 Supplier<String> agentId, OpRequestSink sink) {
            this.manager = manager;
            this.conversationId = conversationId;
            this.agentId = agentId;
            this.sink = sink;
        }

        @Tool(description = "Start a shell command (cmd on Windows) in the background and return immediately "
                + "without blocking the conversation. Use for commands that may take more than ~30 seconds "
                + "(recursive scans, bulk copies, installs, builds) and for long-running or never-exiting ones: "
                + "dev servers, watchers, batch jobs. The command runs detached with the same "
                + "approval as execute (first use needs user approval). You will be AUTOMATICALLY notified in "
                + "this conversation when the command exits - do NOT poll or re-check repeatedly. Interactive "
                + "programs waiting on stdin will exit immediately (stdin is closed). To check progress use "
                + "read_background; to stop use stop_background.")
        public String run_in_background(
                @ToolParam(name = "command", description = "Shell command to run in background") String command,
                @ToolParam(name = "description", required = false,
                        description = "One-line intent of this command, shown to the user as the task name") String description,
                @ToolParam(name = "working_directory", required = false,
                        description = "Working directory (relative to workspace root, optional)") String workingDirectory) {
            if (!sink.request(OperationGrant.OP_SHELL, null, command, null)) {
                return GatedShellTool.DENIED;
            }
            try {
                BackgroundTask t = manager.start(conversationId.get(), agentId.get(), command,
                        description, workingDirectory);
                return "后台任务已启动，立即返回不占回合。\n"
                        + "任务ID：" + t.getId() + "\n"
                        + "PID：" + t.getPid() + "\n"
                        + "输出文件：" + t.getOutputPath() + "\n"
                        + "该命令退出后你会自动收到通知并应向用户汇报结果；期间请继续其他工作，不要轮询。"
                        + "查看进度用 read_background，终止用 stop_background。";
            } catch (Exception e) {
                return "后台任务启动失败：" + e.getMessage();
            }
        }

        @Tool(description = "Read a background task's current status and recent output. Omit task_id to read "
                + "the most recent task of this conversation. Output is capped to the tail; call again with a "
                + "larger tail_chars (max 8000) if you need more. The log file lives outside the workspace "
                + "and cannot be opened with read_file - it is for the user to open from the task chip.")
        public String read_background(
                @ToolParam(name = "task_id", required = false,
                        description = "Background task id (default: most recent task of this conversation)") String taskId,
                @ToolParam(name = "tail_chars", required = false,
                        description = "How many trailing characters of output to return (default 1200)") Integer tailChars) {
            String id = taskId;
            if (id == null || id.isBlank()) {
                var list = manager.listForConversation(conversationId.get());
                if (list.isEmpty()) {
                    return manager.listSummary(conversationId.get());
                }
                id = list.get(0).getId();
            }
            int chars = tailChars == null || tailChars <= 0 ? 1200 : Math.min(tailChars, 8000);
            return manager.describeWithTail(id, chars);
        }

        @Tool(description = "Stop a background task by task id: kills its whole process tree (parent and all "
                + "children). The task will be marked stopped; you will NOT get a completion notification for "
                + "manually stopped tasks.")
        public String stop_background(
                @ToolParam(name = "task_id", required = false,
                        description = "Background task id (default: most recent task of this conversation)") String taskId) {
            String id = taskId;
            if (id == null || id.isBlank()) {
                var list = manager.listForConversation(conversationId.get());
                if (list.isEmpty()) {
                    return "本会话没有后台任务";
                }
                id = list.get(0).getId();
            }
            return manager.stop(id);
        }

        @Tool(description = "List all background tasks of this conversation with their ids, statuses and "
                + "commands. Use read_background for output details.")
        public String list_background() {
            return manager.listSummary(conversationId.get());
        }
    }
}
