package com.guyu.agentteam.service.tool;

import com.guyu.agentteam.entity.OperationGrant;
import com.guyu.agentteam.service.AppLogService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;

import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.function.Supplier;

/**
 * delete_file 工具：沙箱内文件/空目录的永久删除。独立授权类型 OP_FILE_DELETE——
 * 删除不可恢复，不随写文件授权连带放行；目录只支持空目录（非空目录整棵清理交给用户在「文件管理」做）。
 */
public class GatedDeleteTool {

    private final Supplier<List<Path>> rootsSupplier;
    private final Supplier<String> conversationId;
    private final OpRequestSink sink;
    private final AppLogService appLog;

    public GatedDeleteTool(Supplier<List<Path>> rootsSupplier, Supplier<String> conversationId,
                           OpRequestSink sink, AppLogService appLog) {
        this.rootsSupplier = rootsSupplier;
        this.conversationId = conversationId;
        this.sink = sink;
        this.appLog = appLog;
    }

    /** 注册到工具箱（调用方按链路决定是否挂载，沙箱随会话动态解析） */
    public void register(Toolkit toolkit) {
        toolkit.registerTool(this);
    }

    @Tool(name = "delete_file", description = "Permanently delete one file or an EMPTY directory inside the "
            + "sandbox. Irreversible; user must approve via card. Non-empty directories: do NOT delete their "
            + "contents one by one — each delete needs its own approval card and spams the user; tell the "
            + "user to clean such a directory up in File Management instead. Use it to remove intermediate "
            + "artifacts you created.")
    public String deleteFile(
            @ToolParam(name = "path", required = true,
                    description = "Path of the file or empty directory to delete, relative to the workspace "
                            + "root or absolute")
            String path,
            @ToolParam(name = "reason", required = false,
                    description = "One-sentence reason for the approval card: why delete it (what it is / "
                            + "its background) and the expected effect. ALWAYS provide it — approvals without "
                            + "a reason are usually rejected by the user")
            String reason) {
        String t = path == null ? "" : path.trim();
        if (t.startsWith("/")) {
            t = t.substring(1); // 与框架一致的宽松处理：沙箱内相对路径常以 / 开头
        }
        if (t.isEmpty()) {
            return ToolResultText.fail("path 不能为空", "先用 list_files 确认要删除的目标");
        }
        List<Path> roots = rootsSupplier.get();
        Path n;
        try {
            Path raw = Paths.get(t);
            n = (raw.isAbsolute() ? raw : roots.get(0).resolve(raw)).toAbsolutePath().normalize();
        } catch (Exception e) {
            return ToolResultText.fail("路径无效：" + t);
        }
        boolean inside = false;
        for (Path r : roots) {
            Path rr = r.toAbsolutePath().normalize();
            if (n.equals(rr)) {
                return ToolResultText.fail("不能删除工作区根目录本身", "删除单个内容请指定具体路径");
            }
            if (n.startsWith(rr)) {
                inside = true;
                break;
            }
        }
        if (!inside) {
            try {
                appLog.record("error", conversationId.get(), null, "delete_file 拒绝（路径越界）：" + n);
            } catch (Exception ignored) {
                // 日志失败不影响工具结果返回
            }
            return ToolResultText.fail("路径不在授权范围内：" + t,
                    "可访问范围=主工作区+白名单+本会话授权目录，可先 list_files 确认");
        }
        if (!Files.exists(n)) {
            return ToolResultText.fail("目标不存在：" + t, "可先 list_files 或 glob_files 确认路径");
        }
        boolean dir = Files.isDirectory(n);
        String detail = "永久删除" + (dir ? "空目录" : "文件") + "：\n" + n + "\n该操作不可恢复。";
        if (sink != null && !sink.request(OperationGrant.OP_FILE_DELETE, n.toString(), detail, reason)) {
            return "用户未批准本次删除，文件未被删除。请尊重用户的决定，不要原样重复提交；"
                    + "调整方案后确有必要时可再次发起审批。";
        }
        try {
            Files.delete(n);
            return "已永久删除" + (dir ? "空目录" : "文件") + "：" + n;
        } catch (DirectoryNotEmptyException e) {
            return ToolResultText.fail("目录非空，无法直接删除：" + t,
                    "本工具仅删文件与空目录；非空目录的整棵清理请在「文件管理」里进行（逐个删文件会连发审批卡，不建议）");
        } catch (Exception e) {
            String msg = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            try {
                appLog.record("error", conversationId.get(), null,
                        "delete_file 失败：" + ToolResultText.truncate(msg, 2000));
            } catch (Exception ignored) {
                // 日志失败不影响工具结果返回
            }
            return ToolResultText.fail("删除失败：" + msg, "文件被占用时请稍后重试");
        }
    }
}
