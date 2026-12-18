package com.guyu.agentteam.service;

import com.guyu.agentteam.entity.AppLog;
import com.guyu.agentteam.entity.BackgroundTask;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.repository.BackgroundTaskRepository;
import com.guyu.agentteam.repository.ConversationRepository;
import com.guyu.agentteam.repository.MessageRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 后台任务管理器：智能体把长命令放到会话后台运行，不占工具回合。
 * start 即脱管（pump 守护线程读输出落日志文件，EOF 即进程退出）→ 终结落库 → 广播 bgtask_end →
 * 决定唤醒：自然退出才唤醒（手动终止无新信息）；会话忙碌时并成附注留给下一轮（drainMergeNotes），
 * 空闲则走定时任务同款自主回合通道（ChatStreamService.stream + Broadcast）让智能体自动汇报。
 * 同会话多个任务集中结束用 2 秒聚合窗口合并成一次唤醒，防多任务同秒全结束把会话轰成轮次风暴。
 * 进程树终止用 taskkill /T（cmd→npm→node→java 链全灭）；应用退出 PreDestroy 全停防孤儿；
 * 启动时把上次的 running 刷成 interrupted（优雅退出已被全停，这里兜的是崩溃残留的账面状态）。
 */
@Service
public class BackgroundTaskManager {

    /** 单任务输出采集中断线：超过即停采标记截断（防止刷屏命令把磁盘写爆），进程照跑 */
    private static final long CAPTURE_CAP = 64L * 1024 * 1024;
    /** 完成后日志压缩线与保留量：超 64MB 重写为「头 1MB + 标注 + 尾 16MB」（中段丢弃量在标注里如实写明） */
    private static final long COMPACT_OVER = 64L * 1024 * 1024;
    private static final long KEEP_HEAD = 1024 * 1024;
    private static final long KEEP_TAIL = 16L * 1024 * 1024;
    /** 唤醒消息里带的输出尾部与并入附注的总上限 */
    private static final int WAKE_TAIL_CHARS = 800;
    private static final int MERGE_NOTE_MAX = 8000;
    /** 聚合窗口：同会话多任务集中结束时等这么久合并成一次唤醒 */
    private static final long WAKE_DEBOUNCE_MS = 2000;
    /** 树杀后等待进程退出再补一刀的间隔 */
    private static final Duration KILL_WAIT = Duration.ofSeconds(5);

    private final BackgroundTaskRepository tasks;
    private final ConversationRepository conversations;
    private final MessageRepository messages;
    private final MessageService messageService;
    private final AppLogService appLogs;
    private final ObjectProvider<ChatStreamService> chatStream;
    private final ObjectProvider<com.guyu.agentteam.service.orchestration.OrchestrationService> orchestration;
    private final ConversationStreamSupport support;
    private final Path workspaceRoot;
    private final Path logDir;

    /** 活动任务注册表：taskId -> 句柄（进程、停止标记、停采标记） */
    private final Map<String, Handle> running = new ConcurrentHashMap<>();
    /** 唤醒聚合缓冲：conversationId -> 待注入的 (taskId, 文本) 列表 */
    private final Map<String, List<WakeNote>> wakeBuffer = new ConcurrentHashMap<>();
    private final Map<String, Boolean> wakeScheduled = new ConcurrentHashMap<>();
    /** 会话忙碌时暂存的并入附注：下一轮开轮时由 ChatStreamService/OrchestrationService 取走拼进系统提示 */
    private final Map<String, StringBuilder> mergeNotes = new ConcurrentHashMap<>();

    /** 唤醒聚合用单线程调度器：低频后台任务，串行天然限流 */
    private final ScheduledExecutorService wakeFlusher =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "bgtask-wake");
                t.setDaemon(true);
                return t;
            });

    /** 活动任务句柄 */
    private static final class Handle {
        final Process process;
        final String taskId;
        volatile boolean stopRequested;
        volatile boolean captureOverflow;

        Handle(Process process, String taskId) {
            this.process = process;
            this.taskId = taskId;
        }
    }

    /** 一条待唤醒记录 */
    record WakeNote(String taskId, String text) {
    }

    public BackgroundTaskManager(BackgroundTaskRepository tasks, ConversationRepository conversations,
                                 MessageRepository messages, MessageService messageService,
                                 AppLogService appLogs, ObjectProvider<ChatStreamService> chatStream,
                                 ObjectProvider<com.guyu.agentteam.service.orchestration.OrchestrationService> orchestration,
                                 ConversationStreamSupport support,
                                 @Value("${app.workspace.root:./workspace}") String workspaceDir,
                                 @Value("${app.background-task.log-dir:./data/bgtasks}") String logDir) {
        this.tasks = tasks;
        this.conversations = conversations;
        this.messages = messages;
        this.messageService = messageService;
        this.appLogs = appLogs;
        this.chatStream = chatStream;
        this.orchestration = orchestration;
        this.support = support;
        this.workspaceRoot = Paths.get(workspaceDir).toAbsolutePath().normalize();
        this.logDir = Paths.get(logDir).toAbsolutePath().normalize();
    }

    /** 启动清理：上次 JVM 的 running 账面行刷新为 interrupted（优雅退出已被 PreDestroy 全停） */
    @PostConstruct
    void sweepOnBoot() {
        try {
            Files.createDirectories(logDir);
        } catch (IOException e) {
            appLogs.record(AppLog.TYPE_ERROR, null, null, "后台任务日志目录创建失败：" + e);
        }
        for (BackgroundTask t : tasks.findByStatus(BackgroundTask.STATUS_RUNNING)) {
            t.setStatus(BackgroundTask.STATUS_INTERRUPTED);
            t.setEndedAt(System.currentTimeMillis());
            t.setWakeStatus(BackgroundTask.WAKE_NONE);
            tasks.save(t);
            appLogs.record(AppLog.TYPE_BG_TASK, t.getConversationId(), t.getAgentId(),
                    "后台任务被应用重启打断（进程已失联）：" + full(t.getCommand()));
        }
    }

    /** 应用退出全量树杀：不留孤儿进程（我们自己就被 npm start 的残留 java 坑过，这条是硬要求） */
    @PreDestroy
    void stopAllOnShutdown() {
        for (Handle h : List.copyOf(running.values())) {
            treeKillQuietly(pidOf(h.process));
        }
    }

    // ------------------------------------------------------------------ 启动/停止

    /**
     * 启动后台任务：立即返回任务行（含 ID/PID），输出由 pump 守护线程落日志文件。
     * workingDirectory 相对工作区根目录解析，越界拒绝；命令经 cmd /c 执行（与 execute 同口径）。
     */
    public BackgroundTask start(String conversationId, String agentId, String command,
                                String description, String workingDirectory) {
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("命令不能为空");
        }
        Path cwd = resolveCwd(workingDirectory);
        BackgroundTask t = new BackgroundTask();
        t.setId(java.util.UUID.randomUUID().toString().replace("-", ""));
        t.setConversationId(conversationId);
        t.setAgentId(agentId);
        t.setCommand(command);
        t.setDescription(description == null || description.isBlank() ? preview(command) : description.strip());
        t.setStatus(BackgroundTask.STATUS_RUNNING);
        t.setStartedAt(System.currentTimeMillis());
        t.setWakeStatus(BackgroundTask.WAKE_NONE);
        Path logFile = logDir.resolve(t.getId() + ".log");
        try {
            Files.createDirectories(logFile.getParent());
        } catch (IOException e) {
            throw new IllegalStateException("后台任务日志目录创建失败：" + e, e);
        }
        t.setOutputPath(logFile.toString());
        tasks.save(t);
        try {
            ProcessBuilder pb = isWindows()
                    ? new ProcessBuilder("cmd.exe", "/c", command)
                    : new ProcessBuilder("sh", "-c", command);
            pb.directory(cwd.toFile());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            // stdin 关死：后台任务不接交互输入，交互式程序会立即读到 EOF 而不是无限等待
            proc.getOutputStream().close();
            t.setPid(proc.pid());
            tasks.save(t);
            Handle h = new Handle(proc, t.getId());
            running.put(t.getId(), h);
            Thread pump = new Thread(() -> pump(h, t.getId(), logFile), "bgtask-pump-" + t.getId());
            pump.setDaemon(true);
            pump.start();
            return t;
        } catch (IOException e) {
            t.setStatus(BackgroundTask.STATUS_FAILED);
            t.setEndedAt(System.currentTimeMillis());
            t.setWakeStatus(BackgroundTask.WAKE_NONE);
            tasks.save(t);
            throw new IllegalStateException("后台任务启动失败：" + ConversationStreamSupport.errorDetail(e), e);
        }
    }

    /**
     * 终止任务（模型工具与用户面板共用）：进程树 taskkill /T /F。
     * 返回给调用方的结果文本；任务已完成时如实说明并不再动作。
     */
    public String stop(String taskId) {
        Handle h = running.get(taskId);
        BackgroundTask t = tasks.findById(taskId).orElse(null);
        if (t == null) {
            return "任务 " + taskId + " 不存在";
        }
        if (h == null) {
            // 不在注册表：要么已完成，要么重启失联（账面 running）
            String status = t.getStatus();
            if (BackgroundTask.STATUS_RUNNING.equals(status)) {
                t.setStatus(BackgroundTask.STATUS_INTERRUPTED);
                t.setEndedAt(System.currentTimeMillis());
                tasks.save(t);
                return "任务在应用重启后已失联，标记为 interrupted";
            }
            return "任务已结束（" + statusLabel(t) + "），无需终止";
        }
        h.stopRequested = true;
        treeKillQuietly(pidOf(h.process));
        return "已向进程树发送终止（PID " + pidOf(h.process) + "），任务将标记为 stopped";
    }

    /** 会话归档/重置/删除时停掉该会话全部运行中任务：会话没了任务不挂着 */
    public void stopByConversation(String conversationId) {
        for (BackgroundTask t : tasks.findByConversationIdAndStatus(conversationId, BackgroundTask.STATUS_RUNNING)) {
            stop(t.getId());
        }
    }

    /** 会话彻底删除：清任务行与日志文件（仅归档不清账，彻底删除才算完） */
    public void purgeByConversation(String conversationId) {
        stopByConversation(conversationId);
        wakeBuffer.remove(conversationId);
        mergeNotes.remove(conversationId);
        for (BackgroundTask t : tasks.findByConversationIdOrderByStartedAtDesc(conversationId)) {
            if (t.getOutputPath() != null) {
                try {
                    java.nio.file.Files.deleteIfExists(Paths.get(t.getOutputPath()));
                } catch (Exception ignored) {
                    // 删不掉留文件无害（孤立日志），行本身照删
                }
            }
            tasks.delete(t);
        }
    }

    // ------------------------------------------------------------------ 查询

    public List<BackgroundTask> listForConversation(String conversationId) {
        return tasks.findByConversationIdOrderByStartedAtDesc(conversationId);
    }

    /** 读取任务状态与输出尾部（模型工具与面板共用）；尾部按字节从文件末尾取，解码容忍截半个多字节字符 */
    public String describeWithTail(String taskId, int tailChars) {
        BackgroundTask t = tasks.findById(taskId).orElse(null);
        if (t == null) {
            return "任务 " + taskId + " 不存在";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("任务 ").append(taskId)
                .append("\n命令：").append(t.getCommand())
                .append("\n状态：").append(statusLabel(t));
        if (t.getExitCode() != null) {
            sb.append("（退出码 ").append(t.getExitCode()).append("）");
        }
        sb.append("\n输出文件：").append(t.getOutputPath());
        String tail = tailOf(t, tailChars);
        if (!tail.isEmpty()) {
            sb.append("\n最近输出：\n").append(tail);
        } else {
            sb.append("\n（暂无输出）");
        }
        return sb.toString();
    }

    /** 本会话任务清单（模型工具用）：一行一个任务的状态速览 */
    public String listSummary(String conversationId) {
        List<BackgroundTask> list = listForConversation(conversationId);
        if (list.isEmpty()) {
            return "本会话没有后台任务";
        }
        StringBuilder sb = new StringBuilder();
        for (BackgroundTask t : list) {
            sb.append("- ").append(t.getId()).append("  ").append(statusLabel(t));
            if (t.getExitCode() != null) {
                sb.append("（退出码 ").append(t.getExitCode()).append("）");
            }
            sb.append("  ").append(preview(t.getCommand())).append('\n');
        }
        return sb.toString().strip();
    }

    // ------------------------------------------------------------------ 唤醒

    /** 下一轮开轮时取走并入附注（ChatStreamService 拼系统提示时调用），取走即清 */
    public String drainMergeNotes(String conversationId) {
        StringBuilder sb = mergeNotes.remove(conversationId);
        return sb == null ? null : sb.toString();
    }

    // ------------------------------------------------------------------ 内部

    /** 输出泵：读进程合并流落日志文件，EOF 即进程退出——终结、广播、唤醒一条龙 */
    private void pump(Handle h, String taskId, Path logFile) {
        long bytes = 0;
        try {
            try (var in = h.process.getInputStream();
                 var out = Files.newOutputStream(logFile)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (!h.captureOverflow) {
                        out.write(buf, 0, n);
                        bytes += n;
                        if (bytes > CAPTURE_CAP) {
                            h.captureOverflow = true;
                        }
                    }
                    // 超限后继续排空流直到 EOF（保文件不涨），进程照跑
                }
            } catch (IOException ignored) {
                // 进程被强杀时流可能抛异常：正常路径，下面 waitFor 拿退出码
            }
            int code = h.process.waitFor();
            finalizeTask(taskId, code, bytes, h);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 任务终结：落库、压缩日志、广播 bgtask_end、决定唤醒 */
    private void finalizeTask(String taskId, int exitCode, long bytes, Handle h) {
        running.remove(taskId);
        BackgroundTask t = tasks.findById(taskId).orElse(null);
        if (t == null) {
            return;
        }
        boolean stopped = h.stopRequested;
        boolean truncated = h.captureOverflow;
        compactLog(t, bytes, truncated);
        t.setStatus(stopped ? BackgroundTask.STATUS_STOPPED
                : (exitCode == 0 ? BackgroundTask.STATUS_SUCCEEDED : BackgroundTask.STATUS_FAILED));
        t.setExitCode(exitCode);
        t.setEndedAt(System.currentTimeMillis());
        t.setOutputBytes(Math.min(bytes, CAPTURE_CAP));
        t.setOutputTruncated(truncated);
        tasks.save(t);

        // 报错分层：唤醒消息只带尾部 800 字，运行日志叠加尾部 2000 字
        if (!stopped && exitCode != 0) {
            appLogs.record(AppLog.TYPE_ERROR, t.getConversationId(), t.getAgentId(),
                    "后台任务失败（退出码 " + exitCode + "）：" + full(t.getCommand())
                            + "\n输出尾部：\n" + tailOf(t, 2000));
        } else {
            appLogs.record(AppLog.TYPE_BG_TASK, t.getConversationId(), t.getAgentId(),
                    "后台任务结束（" + statusLabel(t) + "，退出码 " + exitCode + "）：" + full(t.getCommand()));
        }

        Map<String, Object> payload = Map.of(
                "conversationId", t.getConversationId(),
                "taskId", t.getId(),
                "ok", !stopped && exitCode == 0,
                "stopped", stopped,
                "exitCode", exitCode);
        try {
            support.broadcastToWatchers(t.getConversationId(), "bgtask_end", payload);
        } catch (Exception ignored) {
            // 广播失败不影响落库与唤醒
        }

        if (stopped) {
            return; // 手动终止无新信息，不唤醒（既定取舍）
        }
        enqueueWake(t);
    }

    /** 唤醒入队 + 同会话 2 秒聚合窗口：集中结束的任务合并成一次唤醒（发送/并入状态由 flushWake 落定） */
    private void enqueueWake(BackgroundTask t) {
        String note = buildWakeNote(t);
        synchronized (wakeBuffer) {
            wakeBuffer.computeIfAbsent(t.getConversationId(), k -> new ArrayList<>()).add(new WakeNote(t.getId(), note));
            if (wakeScheduled.putIfAbsent(t.getConversationId(), true) != null) {
                return;
            }
        }
        wakeFlusher.schedule(() -> flushWake(t.getConversationId()), WAKE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    }

    /** 聚合窗口到期：会话忙则并成附注留给下一轮，空闲则走自主回合通道唤醒智能体汇报 */
    private void flushWake(String conversationId) {
        List<WakeNote> notes;
        synchronized (wakeBuffer) {
            wakeScheduled.remove(conversationId);
            notes = wakeBuffer.remove(conversationId);
        }
        if (notes == null || notes.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (WakeNote n : notes) {
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(n.text());
        }
        ChatStreamService stream = chatStream.getIfAvailable();
        if (stream == null) {
            stashMerge(conversationId, sb.toString());
            return;
        }
        // 会话忙碌：不打断进行中的回复，附注留给下一轮开轮时拼进系统提示。
        // 忙碌判定须覆盖两张注册表：delegate 驱动的项目群协作段只登记在编排注册表
        // （OrchestrationService.runs），只查回复轮会把协作中的群误判空闲，在同一群里再开一轮
        // 普通回复、与成员输出交错写库
        if (busy(conversationId)) {
            stashMerge(conversationId, sb.toString());
            markWoke(notes, BackgroundTask.WAKE_MERGED);
            return;
        }
        Conversation conv = conversations.findById(conversationId).orElse(null);
        if (conv == null || conv.getArchivedAt() != null) {
            markWoke(notes, BackgroundTask.WAKE_NONE);
            return;
        }
        // 群聊没有编排者时不自动唤醒（全员唤醒既吵且无主）：只留指示条
        if ("group".equals(conv.getType()) && (conv.getHostAgentId() == null || conv.getHostAgentId().isBlank())) {
            markWoke(notes, BackgroundTask.WAKE_NONE);
            return;
        }
        try {
            // senderId=bgtask：界面按系统分隔条渲染（不冒充用户气泡），模型侧仍是用户轮次参与上下文
            Message m = messageService.createUserMessage(conv, sb.toString(), List.of(), "bgtask");
            messages.save(m);
            // 占轮失败（判定空闲与开轮之间恰有新回合开跑）：唤醒消息已落库但回合没开——按忙碌并入，
            // 附注由下一轮取走；唤醒消息本身已在历史里，下一轮模型看得到，结果不丢
            // （对照定时任务触发对同一竞态的顺延重试）
            if (stream.stream(new ConversationStreamSupport.Broadcast(conversationId), conv, m)) {
                markWoke(notes, BackgroundTask.WAKE_SENT);
            } else {
                stashMerge(conversationId, sb.toString());
                markWoke(notes, BackgroundTask.WAKE_MERGED);
            }
        } catch (Exception e) {
            appLogs.record(AppLog.TYPE_ERROR, conversationId, null,
                    "后台任务唤醒回合触发失败：" + ConversationStreamSupport.errorDetail(e));
            stashMerge(conversationId, sb.toString());
            markWoke(notes, BackgroundTask.WAKE_MERGED);
        }
    }

    /** 会话忙碌：回复轮（ChatStreamService）或协作段（编排注册表，含项目群 delegate）任一进行中 */
    private boolean busy(String conversationId) {
        ChatStreamService stream = chatStream.getIfAvailable();
        if (stream != null && stream.isRunning(conversationId)) {
            return true;
        }
        var orch = orchestration.getIfAvailable();
        return orch != null && orch.isRunActive(conversationId);
    }

    /** 单条唤醒文本：一句话事实 + 输出尾部 + 行为约束（对齐定时任务触发消息的口径） */
    private String buildWakeNote(BackgroundTask t) {
        boolean ok = t.getExitCode() != null && t.getExitCode() == 0;
        return "【后台任务结束·" + (t.getDescription() == null ? preview(t.getCommand()) : t.getDescription()) + "】\n"
                + "命令「" + preview(t.getCommand()) + "」已结束，退出码 " + t.getExitCode() + (ok ? "（成功）" : "（失败）") + "。\n"
                + "最近输出：\n" + (tailOf(t, WAKE_TAIL_CHARS).isEmpty() ? "（无输出）" : tailOf(t, WAKE_TAIL_CHARS)) + "\n"
                + "说明：这是后台任务结束的自动通知，不是用户新请求——基于结果如实继续处理或汇报即可，"
                + "不要重新执行已完成的工作，不要调用 run_in_background 重跑同一命令。";
    }

    /** 并入附注：给下一轮系统提示用，总量封顶防止把上下文撑爆 */
    private void stashMerge(String conversationId, String text) {
        synchronized (mergeNotes) {
            StringBuilder sb = mergeNotes.computeIfAbsent(conversationId, k -> new StringBuilder());
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(text);
            if (sb.length() > MERGE_NOTE_MAX) {
                sb.setLength(MERGE_NOTE_MAX);
                sb.append("…（多个任务结果过长已截断，详情可用 read_background 查询）");
            }
        }
    }

    private void markWoke(List<WakeNote> notes, String status) {
        for (WakeNote n : notes) {
            tasks.findById(n.taskId()).ifPresent(row -> {
                row.setWakeStatus(status);
                tasks.save(row);
            });
        }
    }

    // ------------------------------------------------------------------ 日志文件

    /** 完成后压缩日志：超 4MB 重写为「头 64KB + 标注 + 尾 3MB」，丢的中段如实标注 */
    private void compactLog(BackgroundTask t, long bytes, boolean truncated) {
        Path f = Paths.get(t.getOutputPath());
        if (bytes <= COMPACT_OVER) {
            return;
        }
        try {
            byte[] head = new byte[(int) KEEP_HEAD];
            byte[] tail = new byte[(int) Math.min(KEEP_TAIL, bytes - KEEP_HEAD)];
            try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "r")) {
                raf.readFully(head);
                raf.seek(bytes - tail.length);
                raf.readFully(tail);
            }
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            try (var out = Files.newOutputStream(tmp)) {
                out.write(head);
                out.write(("\n…[输出超限，中段 " + (bytes - KEEP_HEAD - tail.length)
                        + " 字节已丢弃]…\n").getBytes(StandardCharsets.UTF_8));
                out.write(tail);
            }
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            appLogs.record(AppLog.TYPE_ERROR, t.getConversationId(), t.getAgentId(),
                    "后台任务日志压缩失败：" + e);
        }
    }

    /** 从日志文件末尾取尾部文本；容忍截半个 UTF-8 字符（解码时丢弃首行残字） */
    private String tailOf(BackgroundTask t, int chars) {
        Path f = Paths.get(t.getOutputPath());
        if (!Files.exists(f)) {
            return "";
        }
        try {
            long size = Files.size(f);
            int read = (int) Math.min(size, (long) chars * 3 + 64);
            byte[] buf = new byte[read];
            try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "r")) {
                raf.seek(size - read);
                raf.readFully(buf);
            }
            String s = new String(buf, StandardCharsets.UTF_8);
            if (read < size && s.indexOf('\n') >= 0) {
                s = s.substring(s.indexOf('\n') + 1); // 掐掉被截半的首行
            }
            int n = s.length();
            return n > chars ? s.substring(n - chars) : s;
        } catch (IOException e) {
            return "";
        }
    }

    // ------------------------------------------------------------------ 工具

    private Path resolveCwd(String workingDirectory) {
        if (workingDirectory == null || workingDirectory.isBlank()) {
            return workspaceRoot;
        }
        Path p = workspaceRoot.resolve(workingDirectory).normalize();
        if (!p.startsWith(workspaceRoot)) {
            throw new IllegalArgumentException("working_directory 越出工作区：" + workingDirectory);
        }
        return p;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static long pidOf(Process p) {
        try {
            return p.pid();
        } catch (UnsupportedOperationException e) {
            return -1;
        }
    }

    /** 进程树终止：taskkill /T /F（cmd→npm→node→java 链全灭）；找不到/已退出静默 */
    private void treeKillQuietly(long pid) {
        if (pid <= 0) {
            return;
        }
        try {
            ProcessBuilder pb = isWindows()
                    ? new ProcessBuilder("taskkill", "/PID", String.valueOf(pid), "/T", "/F")
                    : new ProcessBuilder("kill", "-9", String.valueOf(pid));
            pb.start().waitFor(KILL_WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 终止失败留给 pump EOF 兜底；进程若仍在，面板可再停一次
        }
    }

    private static String preview(String command) {
        String c = command == null ? "" : command.strip();
        return c.length() > 60 ? c.substring(0, 60) + "…" : c;
    }

    /** 日志详情用全量命令（不截断）：运行日志必须完整，preview 只用于折叠行标题/工具摘要/模型附注 */
    private static String full(String command) {
        return command == null ? "" : command.strip();
    }

    private static String statusLabel(BackgroundTask t) {
        return switch (t.getStatus()) {
            case BackgroundTask.STATUS_RUNNING -> "运行中";
            case BackgroundTask.STATUS_SUCCEEDED -> "已成功退出";
            case BackgroundTask.STATUS_FAILED -> "失败退出";
            case BackgroundTask.STATUS_STOPPED -> "已终止";
            case BackgroundTask.STATUS_INTERRUPTED -> "应用重启后失联";
            default -> t.getStatus();
        };
    }
}
