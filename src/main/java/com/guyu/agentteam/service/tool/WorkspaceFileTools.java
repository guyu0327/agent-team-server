package com.guyu.agentteam.service.tool;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.entity.ConversationFileGrant;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.entity.OperationGrant;
import com.guyu.agentteam.repository.ConversationFileGrantRepository;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.service.SettingsStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.tool.FilesystemTool;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * 智能体文件工具：路径沙箱 = 主工作区目录 + 白名单目录 + 当前会话的文件授权，
 * 前两者通过设置 API 运行时可改，会话授权来自聊天中附加的文件/文件夹。
 * 规则：相对路径解析到主工作区；绝对路径必须落在允许范围内。
 * 读写实现采用 harness 框架的 FilesystemTool（read_file/write_file/edit_file/
 * grep_files/glob_files/list_files），其中 write/edit 与 shell 命令（execute）是
 * 受控操作：调用时经 {@link OpRequestSink} 弹审批卡片等用户决定，拒绝则不执行。
 */
@Service
public class WorkspaceFileTools {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceFileTools.class);

    public static final String KEY_ROOT = "workspace.root";
    /** 最近一次迁移的源主根：库内引用修复（v3）的改写来源 */
    public static final String KEY_ROOT_PREVIOUS = "workspace.root.previous";
    public static final String KEY_EXTRA_DIRS = "workspace.extraDirs";

    private final SettingsStore store;
    private final ConversationFileGrantRepository grants;
    private final com.guyu.agentteam.repository.ConversationRepository conversations;
    private final MessageRepository messages;
    /** 运行日志：工具失败落 error 类条目（报错分层——模型侧简短建议，日志留全量线索） */
    private final com.guyu.agentteam.service.AppLogService appLog;
    /** 未做过任何设置时使用的主工作区目录（来自 yaml） */
    private final Path defaultRoot;
    /** 应用安装目录（main.js 经 --app.install.dir 传入 + 从 jar 路径推断的兜底）：主工作区禁止落入其中 */
    private final List<Path> installDirs;

    /** 允许读写的根目录，第一个是主工作区，其余是白名单目录 */
    private volatile List<Path> allowedRoots = List.of();

    /** 迁移专用单线程：一次只有一个迁移在跑；跨盘搬移几 GB 可能持续几十秒，不能占着 HTTP 线程 */
    private final ExecutorService mover = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "workspace-mover");
        t.setDaemon(true);
        return t;
    });

    /** 当前迁移进度；null=本次运行从未迁移过 */
    private final AtomicReference<MigrateProgress> migrateState = new AtomicReference<>(null);

    @PreDestroy
    void shutdownMover() {
        mover.shutdownNow();
    }

    /** 工作区迁移进度（前端轮询）；running 迁移中，done 成功收尾，failed 失败收尾（error 给前端展示） */
    public record MigrateProgress(boolean running, boolean done, boolean failed, long totalBytes, long copiedBytes, String error) {
    }

    /** 供前端轮询的迁移进度 */
    public MigrateProgress migrateProgress() {
        MigrateProgress p = migrateState.get();
        return p == null ? new MigrateProgress(false, false, false, 0, 0, null) : p;
    }

    public WorkspaceFileTools(SettingsStore store,
                              ConversationFileGrantRepository grants,
                              com.guyu.agentteam.repository.ConversationRepository conversations,
                              MessageRepository messages,
                              com.guyu.agentteam.service.AppLogService appLog,
                              @Value("${app.workspace.root:./workspace}") String defaultRootDir,
                              @Value("${app.install.dir:}") String installDirParam) {
        this.store = store;
        this.grants = grants;
        this.conversations = conversations;
        this.messages = messages;
        this.appLog = appLog;
        this.defaultRoot = Paths.get(defaultRootDir).toAbsolutePath().normalize();
        // 一台机器可能并存多份安装（开发副本/安装版），卸载重装任何一份都会清空它自己的目录——
        // 守卫目录 = 本实例安装目录（main.js 传入）+ jar 结构推断 + 注册表卸载项里发现的其他副本
        Set<Path> guards = new LinkedHashSet<>();
        if (installDirParam != null && !installDirParam.isBlank()) {
            guards.add(Paths.get(installDirParam.trim()).toAbsolutePath().normalize());
        }
        Path inferred = inferInstallRoot();
        if (inferred != null) {
            guards.add(inferred);
        }
        guards.addAll(discoverSiblingInstalls());
        this.installDirs = List.copyOf(guards);
    }

    /**
     * 从 jar 路径推断安装目录（兜底，防 main.js 未传参的裸跑场景）：
     * java -jar 启动时 java.class.path 即 jar 绝对路径；打包结构为
     * &lt;安装目录&gt;/resources/server/agent-team-server.jar，jar 目录的上两级即安装目录；
     * 结构不符（如 IDE 跑 classes、多路径 classpath）返回 null 不设防。
     */
    private static Path inferInstallRoot() {
        try {
            String cp = System.getProperty("java.class.path", "");
            if (cp.isBlank() || cp.contains(File.pathSeparator)) {
                return null;
            }
            Path jar = Paths.get(cp).toAbsolutePath().normalize();
            Path serverDir = jar.getParent();
            Path resourcesDir = serverDir == null ? null : serverDir.getParent();
            if (serverDir != null && resourcesDir != null
                    && "server".equals(serverDir.getFileName().toString())
                    && "resources".equals(resourcesDir.getFileName().toString())) {
                return resourcesDir.getParent();
            }
        } catch (Exception ignored) {
            // 推断失败仅缺一道防护，不影响主流程
        }
        return null;
    }

    /**
     * 从系统卸载项发现本应用其他副本的安装目录（仅 Windows）：枚举 HKCU/HKLM 的
     * Uninstall 键，DisplayName 归一后含「agentteam」即视为本应用副本；
     * InstallLocation 缺失时从 DisplayIcon（exe 路径）反推目录。非 Windows 或读取失败返回空。
     */
    private static List<Path> discoverSiblingInstalls() {
        List<Path> out = new ArrayList<>();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("win")) {
            return out;
        }
        try {
            for (WinReg.HKEY root : new WinReg.HKEY[]{WinReg.HKEY_CURRENT_USER, WinReg.HKEY_LOCAL_MACHINE}) {
                String uninstallPath = "Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall";
                for (String sub : Advapi32Util.registryGetKeys(root, uninstallPath)) {
                    String keyPath = uninstallPath + "\\" + sub;
                    String displayName = regStringValue(root, keyPath, "DisplayName");
                    if (displayName == null) continue;
                    String norm = displayName.toLowerCase(Locale.ROOT).replaceAll("[\\s_-]", "");
                    if (!norm.contains("agentteam")) continue;
                    Path dir = null;
                    String installLocation = regStringValue(root, keyPath, "InstallLocation");
                    if (installLocation != null && !installLocation.isBlank()) {
                        dir = Paths.get(installLocation.replace("\"", "").trim());
                    } else {
                        String displayIcon = regStringValue(root, keyPath, "DisplayIcon");
                        if (displayIcon != null && !displayIcon.isBlank()) {
                            Path exe = Paths.get(displayIcon.split(",")[0].replace("\"", "").trim());
                            Path parent = exe.getParent();
                            if (parent != null) dir = parent;
                        }
                    }
                    if (dir != null) {
                        out.add(dir.toAbsolutePath().normalize());
                    }
                }
            }
        } catch (Throwable ignored) {
            // 非 Windows 或 JNA 不可用：缺跨副本防护，不影响主流程
        }
        return out;
    }

    /** 读注册表字符串值，值不存在返回 null */
    private static String regStringValue(WinReg.HKEY root, String keyPath, String name) {
        try {
            return Advapi32Util.registryGetStringValue(root, keyPath, name);
        } catch (Throwable e) {
            return null;
        }
    }

    /** 主工作区禁止落入安装目录（含等于）：重装/卸载会整目录清空，工作区文件会随之丢失 */
    private void assertNotInsideInstallDir(Path root) {
        for (Path guard : installDirs) {
            if (root.equals(guard) || root.startsWith(guard)) {
                throw ApiException.badRequest(
                        "工作区不能设置在应用安装目录内（" + guard + "）：重装或卸载应用会清空该目录，请选择安装目录以外的位置");
            }
        }
    }

    /**
     * 会话工作区：目录规范化为绝对路径、禁落安装目录、不存在时自动创建，返回规范化绝对路径。
     * 仅群聊支持（建群指定或群菜单修改），调用方负责类型校验。
     */
    public String normalizeConversationWorkspace(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("会话工作区目录不能为空");
        }
        Path root = Paths.get(raw.trim()).toAbsolutePath().normalize();
        assertNotInsideInstallDir(root);
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw ApiException.badRequest("无法创建会话工作区目录：" + root + "（" + e.getMessage() + "）");
        }
        return root.toString();
    }

    /** 会话工作区目录（绝对路径）：未设置/空白/会话不存在返回 null（按全局主工作区处理） */
    private Path conversationWorkspace(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        String ws = conversations.findById(conversationId)
                .map(c -> c.getWorkspace())
                .filter(w -> w != null && !w.isBlank())
                .orElse(null);
        return ws == null ? null : Paths.get(ws).toAbsolutePath().normalize();
    }

    /** 会话生效的主工作区根目录：设置了会话工作区则用它，否则全局主工作区 */
    public String primaryRootFor(String conversationId) {
        Path ws = conversationWorkspace(conversationId);
        return ws != null ? ws.toString() : allowedRoots.get(0).toString();
    }

    @PostConstruct
    void load() {
        String savedRoot = store.read(KEY_ROOT);
        List<Path> roots = new ArrayList<>();
        roots.add(savedRoot == null ? defaultRoot : Paths.get(savedRoot).toAbsolutePath().normalize());
        String savedExtra = store.read(KEY_EXTRA_DIRS);
        if (savedExtra != null) {
            for (String line : savedExtra.split("\n")) {
                if (!line.isBlank()) {
                    roots.add(Paths.get(line.trim()).toAbsolutePath().normalize());
                }
            }
        }
        try {
            ensureDirs(roots);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建工作区目录：" + e.getMessage(), e);
        }
        // 存量用户的兜底提醒：旧版本没有安装目录防护，已把主工作区设在安装目录内的要在运行日志里亮出来
        if (savedRoot != null) {
            try {
                assertNotInsideInstallDir(roots.get(0));
            } catch (ApiException e) {
                appLog.record("error", null, null,
                        "主工作区位于应用安装目录内，重装或卸载应用会丢失全部工作区文件，请尽快在设置→文件沙箱迁移到其他位置：" + e.getMessage());
            }
        }
        allowedRoots = List.copyOf(roots);
    }

    /**
     * 校验并应用新的沙箱范围：主目录可相对（相对进程工作目录），白名单必须绝对路径。
     * migrate=true 且主目录变更时，把旧主工作区的内容整体搬到新目录并改写消息附件与
     * 文件授权里的旧绝对路径（历史引用不失效）。搬移走后台线程（几 GB 跨盘可能几十秒），
     * 接口立刻返回，进度经 {@link #migrateProgress()} 轮询；迁移全部就位后才切换沙箱落库。
     */
    public synchronized void updateSandbox(String rootDir, List<String> extraDirs, boolean migrate) {
        if (rootDir == null || rootDir.isBlank()) {
            throw ApiException.badRequest("主工作区目录不能为空");
        }
        MigrateProgress cur = migrateState.get();
        if (cur != null && cur.running()) {
            throw new ApiException(409, "工作区迁移正在进行中，请等待完成后再修改设置");
        }
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(Paths.get(rootDir.trim()).toAbsolutePath().normalize());
        for (String raw : extraDirs == null ? List.<String>of() : extraDirs) {
            String dir = raw == null ? "" : raw.trim();
            if (dir.isEmpty()) continue;
            Path p = Paths.get(dir);
            if (!p.isAbsolute()) {
                throw ApiException.badRequest("白名单目录必须是绝对路径：" + dir);
            }
            roots.add(p.normalize());
        }
        List<Path> list = new ArrayList<>(roots);
        try {
            ensureDirs(list);
        } catch (IOException e) {
            throw ApiException.badRequest("无法创建目录：" + e.getMessage());
        }
        assertNotInsideInstallDir(list.get(0));
        Path oldRoot = allowedRoots.get(0);
        Path newRoot = list.get(0);
        if (migrate && !newRoot.equals(oldRoot)) {
            migrateState.set(new MigrateProgress(true, false, false, 0, 0, null));
            mover.execute(() -> runMigration(oldRoot, newRoot, list));
            return;
        }
        applyRoots(list);
    }

    /** 沙箱范围落库并生效（普通保存与迁移完成共用） */
    private synchronized void applyRoots(List<Path> roots) {
        store.write(KEY_ROOT, roots.get(0).toString());
        store.write(KEY_EXTRA_DIRS, String.join("\n", roots.stream().skip(1).map(Path::toString).toList()));
        allowedRoots = List.copyOf(roots);
    }

    /** 迁移线程体：先量总大小，再逐项搬移回报进度，成功后改写库内引用并切换沙箱 */
    private void runMigration(Path oldRoot, Path newRoot, List<Path> roots) {
        try {
            long total = dirSize(oldRoot);
            ProgressMeter meter = new ProgressMeter(total);
            meter.publish();
            moveWorkspace(oldRoot, newRoot, meter);
            store.write(KEY_ROOT_PREVIOUS, oldRoot.toString());
            rewriteReferences(oldRoot, newRoot);
            applyRoots(roots);
            migrateState.set(new MigrateProgress(false, true, false, total, meter.copied, null));
            log.info("主工作区已迁移：{} -> {}，共 {} 字节", oldRoot, newRoot, meter.copied);
        } catch (Exception e) {
            log.warn("主工作区迁移失败：{}", e.toString(), e);
            migrateState.set(new MigrateProgress(false, false, true, 0, 0, e.getMessage()));
        }
    }

    /**
     * 迁移进度累加器：逐文件累加已迁移字节并发布到 migrateState。
     * 限频 200ms——前端 400ms 轮询，每文件都发纯属浪费；最后一次加完停在了限频窗口内，
     * 由收尾的 done 快照兜底（自带精确 copied）。
     */
    private final class ProgressMeter {
        final long total;
        long copied;
        long lastPublish;

        ProgressMeter(long total) {
            this.total = total;
        }

        synchronized void add(long n) {
            copied += n;
            long now = System.currentTimeMillis();
            if (now - lastPublish >= 200) {
                lastPublish = now;
                publish();
            }
        }

        void publish() {
            migrateState.set(new MigrateProgress(true, false, false, total, copied, null));
        }
    }

    /** 旧工作区总大小（迁移进度分母）；点开头目录跳过（与搬移范围一致） */
    private long dirSize(Path root) {
        long[] total = {0};
        try {
            Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                    // 根目录本身不算（名字可能带点），只跳过内部的点目录
                    return dir.equals(root) || !dir.getFileName().toString().startsWith(".")
                            ? java.nio.file.FileVisitResult.CONTINUE
                            : java.nio.file.FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(Path p, java.nio.file.attribute.BasicFileAttributes attrs) {
                    total[0] += attrs.size();
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // 读不全按已读部分算
        }
        return total[0];
    }

    /** 旧主工作区内容逐项搬入新目录：重名或被占用（如正在产出的文件）的留在原地不报错 */
    private void moveWorkspace(Path oldRoot, Path newRoot, ProgressMeter meter) {
        try (Stream<Path> list = Files.list(oldRoot)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (name.startsWith(".")) {
                    continue;
                }
                Path target = newRoot.resolve(name);
                if (Files.exists(target)) {
                    continue;
                }
                try {
                    moveRecursively(p, target, meter);
                } catch (IOException ignored) {
                    // 单项搬不动留在旧目录，不中断整体迁移
                }
            }
        } catch (IOException e) {
            throw ApiException.badRequest("旧工作区读取失败：" + e.getMessage());
        }
    }

    /**
     * 目录/文件的完整搬移。java 的 Files.move 对目录跨盘符（C:→D:）不支持，
     * 非空目录会直接抛 DirectoryNotEmptyException——主工作区常从一个盘换到另一个盘，
     * 必须自实现：目录递归逐项搬（文件级 move 跨盘会自动回退为复制+删除），搬空后删掉源目录。
     */
    private void moveRecursively(Path src, Path dst, ProgressMeter meter) throws IOException {
        if (Files.isRegularFile(src)) {
            long size = Files.size(src);
            Files.move(src, dst);
            meter.add(size);
            return;
        }
        Files.createDirectories(dst);
        IOException failure = null;
        try (Stream<Path> list = Files.list(src)) {
            for (Path child : list.toList()) {
                Path t = dst.resolve(child.getFileName().toString());
                try {
                    if (Files.isDirectory(child)) {
                        moveRecursively(child, t, meter);
                    } else {
                        long size = Files.size(child);
                        Files.move(child, t);
                        meter.add(size);
                    }
                } catch (IOException e) {
                    failure = e; // 单个子项搬不动（被占用）：留在原地，继续搬其余
                }
            }
        }
        if (failure != null) {
            return; // 有残留子项：源目录留着，视为本项未迁移
        }
        try {
            Files.delete(src);
        } catch (IOException ignored) {
            // 源目录删不掉（句柄未释放）不影响：内容已就位
        }
    }

    /**
     * 主目录搬移后的库内路径改写（消息正文/附件/工具活动 JSON、会话文件授权），旧根前缀整体换成新根。
     * 护栏：目标文件真实存在才改写——个别文件搬移失败时，其引用保持指向旧位置，不制造断链。
     */
    public void rewriteReferences(Path oldRoot, Path newRoot) {
        Function<String, String> rewrite = raw -> {
            if (raw == null || raw.isBlank()) {
                return raw;
            }
            Path p;
            try {
                p = Paths.get(raw).toAbsolutePath().normalize();
            } catch (Exception e) {
                return raw;
            }
            if (!p.startsWith(oldRoot)) {
                return raw;
            }
            Path rel = oldRoot.relativize(p);
            if (rel.getNameCount() == 0) {
                return raw;
            }
            Path np = newRoot.resolve(rel);
            return Files.exists(np) ? np.toString() : raw;
        };
        for (Message m : messages.findAll()) {
            boolean dirty = false;
            // 正文里的路径（生图以 ![image](绝对路径) 嵌进回复文本）按同一护栏改写
            String content = rewriteInText(m.getContent(), oldRoot, rewrite, false);
            if (content != m.getContent()) {
                m.setContent(content);
                dirty = true;
            }
            String json = m.getAttachments();
            if (json != null && !json.isBlank()) {
                List<Json.Attachment> list = Json.readAttachments(json);
                if (list != null && !list.isEmpty()) {
                    List<Json.Attachment> out = null;
                    for (int i = 0; i < list.size(); i++) {
                        Json.Attachment a = list.get(i);
                        String np = rewrite.apply(a.path());
                        if (!np.equals(a.path())) {
                            if (out == null) {
                                out = new ArrayList<>(list);
                            }
                            out.set(i, new Json.Attachment(np, a.type(), a.name(), a.consumed()));
                        }
                    }
                    if (out != null) {
                        m.setAttachments(Json.writeAttachments(out));
                        dirty = true;
                    }
                }
            }
            // 工具调用目标 JSON（列路径的折叠条等）：JSON 转义形态的反斜杠按转义口径匹配
            String activity = rewriteInText(m.getToolActivity(), oldRoot, rewrite, true);
            if (activity != m.getToolActivity()) {
                m.setToolActivity(activity);
                dirty = true;
            }
            if (dirty) {
                messages.save(m);
            }
        }
        for (ConversationFileGrant g : grants.findAll()) {
            String np = rewrite.apply(g.getPath());
            if (np.equals(g.getPath())) {
                continue;
            }
            // path 是复合主键的一部分，不能原地改：先插新再删旧（插新失败旧授权仍在，不丢授权）
            try {
                grants.save(new ConversationFileGrant(
                        g.getConversationId(), np, g.getType(), g.getName(), g.getGrantedAt()));
                grants.delete(g);
            } catch (Exception ignored) {
                // 改写失败的授权保留旧值，不影响目录切换本身
            }
        }
    }

    /** 在自由文本里扫描以旧根为前缀的路径并按护栏改写；jsonEscaped 时按 JSON 反斜杠转义口径匹配与回写 */
    private String rewriteInText(String raw, Path oldRoot, Function<String, String> rewrite, boolean jsonEscaped) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        // 库内两种写法并存（早期消息正文用正斜杠、新消息与 JSON 用反斜杠），分隔符两侧都匹配；
        // JSON 转义形态下一个分隔符占两字符，用 {1,2} 兼容。
        // 不能对整条路径 Pattern.quote 后替换反斜杠——\Q/\E 标记本身含反斜杠会被一并打碎，
        // 逐段 quote 再用分隔符字符类拼接
        String sep = jsonEscaped ? "[/\\\\]{1,2}" : "[/\\\\]";
        String[] parts = oldRoot.toString().split(java.util.regex.Pattern.quote("\\"));
        StringBuilder quoted = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                quoted.append(sep);
            }
            quoted.append(java.util.regex.Pattern.quote(parts[i]));
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(quoted + "[^\\s\"')<>|*?!]*").matcher(raw);
        // 零匹配原样返回入参引用：调用方用引用比较判脏（content != m.getContent()），
        // 返回新对象会让每次迁移对全部消息无条件 UPDATE（几万条空写、WAL 无谓膨胀）
        if (!m.find()) {
            return raw;
        }
        StringBuilder sb = new StringBuilder();
        int last = 0;
        boolean changed = false;
        do {
            String found = m.group();
            String plain = jsonEscaped ? found.replace("\\\\", "\\") : found;
            String np = rewrite.apply(plain);
            sb.append(raw, last, m.start());
            if (np.equals(plain)) {
                sb.append(found);
            } else {
                sb.append(jsonEscaped ? np.replace("\\", "\\\\") : np);
                changed = true;
            }
            last = m.end();
        } while (m.find());
        sb.append(raw, last, raw.length());
        return changed ? sb.toString() : raw;
    }

    private void ensureDirs(List<Path> roots) throws IOException {
        for (Path p : roots) {
            Files.createDirectories(p);
        }
    }

    /** 当前生效的主工作区目录（绝对路径） */
    public String primaryRoot() {
        return allowedRoots.get(0).toString();
    }

    /** 从未改过设置时的默认主工作区（应用数据目录下的 workspace） */
    public Path defaultWorkspaceRoot() {
        return defaultRoot;
    }

    /** 当前生效的白名单目录（绝对路径） */
    public List<String> extraRoots() {
        return allowedRoots.stream().skip(1).map(Path::toString).toList();
    }

    /** 全局沙箱 + 会话工作区 + 会话授权合并后的允许根目录；会话工作区在首位（相对路径基准），未设置时全局主工作区在首位 */
    public List<Path> allowedRootsFor(String conversationId) {
        List<Path> roots = new ArrayList<>();
        Path ws = conversationWorkspace(conversationId);
        if (ws != null) {
            roots.add(ws);
        }
        roots.addAll(allowedRoots);
        for (ConversationFileGrant g : conversationGrants(conversationId)) {
            try {
                roots.add(Paths.get(g.getPath()).normalize());
            } catch (Exception ignored) {
                // 授权路径非法时忽略，不影响其他目录
            }
        }
        return roots;
    }

    private List<ConversationFileGrant> conversationGrants(String conversationId) {
        return conversationId == null || conversationId.isBlank()
                ? List.of()
                : grants.findByConversationIdOrderByGrantedAtAsc(conversationId);
    }

    /**
     * 拼进智能体 system prompt 的文件工具使用说明。
     * background=true 时受控操作按配置自动放行/拒绝（定时任务触发回合或微信通道回合），
     * 提示词据实描述，避免模型向用户谎报「正在等待批准」或因以为要等人而放弃执行。
     * fromWechat 与定时任务回合必须区分措辞：若把微信聊天轮说成「定时任务的后台触发回合」，
     * 模型会拿任务触发的模式去套正常的聊天消息（如推测"用户只发了个时间戳"），产生幻觉。
     */
    public String promptNote(String conversationId, boolean background, boolean fromWechat) {
        Path ws = conversationWorkspace(conversationId);
        StringBuilder sb = new StringBuilder("文件工具说明：沙箱内可使用 read_file（读取文本，支持 offset/limit 分页）、")
                .append("grep_files（按内容搜索文件）、glob_files（按通配符查找文件）、list_files（列出目录内容）、")
                .append("view_image（查看图片：把 png/jpg 等图片文件重新注入为可看的图像，适用于重看已阅的历史图片）。");
        if (ws != null) {
            // 会话专属工作区：相对路径基准与沙箱首根换成本会话目录，全局主工作区降级为普通允许根
            sb.append("本会话已指定专属工作区，相对路径相对于本会话工作区根目录 ").append(ws)
                    .append("；绝对路径允许当且仅当位于会话工作区、主工作区或白名单目录");
        } else {
            sb.append("相对路径相对于主工作区根目录 ").append(primaryRoot())
                    .append("；绝对路径允许当且仅当位于主工作区或白名单目录");
        }
        sb.append("。新生成的文件请统一保存到 files/ 目录下，按项目或功能建子目录归类")
                .append("（如 files/市场调研/报告.md、files/代码/订单系统/），不要散落在工作区根目录，方便用户查找与清理")
                .append("。技能安装：把技能文件夹（含 SKILL.md）放进工作区根目录的 .agents/skills 下，")
                .append("即成为该会话的工作区技能、对会话全体成员生效（下一轮可用）；也可用 install_skill 工具安装到全局技能库或工作区");
        List<String> extras = extraRoots();
        if (extras.isEmpty()) {
            sb.append("。");
        } else {
            sb.append("：").append(String.join("、", extras)).append("。");
        }
        List<ConversationFileGrant> mine = conversationGrants(conversationId);
        if (!mine.isEmpty()) {
            sb.append("用户已为本会话授权下列文件/目录（通常是用户附加的资料或任务目标），你可以直接读写：\n");
            for (ConversationFileGrant g : mine) {
                sb.append("- ").append(ConversationFileGrant.TYPE_DIR.equals(g.getType()) ? "[文件夹] " : "[文件] ")
                        .append(g.getPath()).append("\n");
            }
        }
        if (background) {
            sb.append("write_file（写入/覆盖文本文件）、edit_file（精确替换内容）与 execute（执行 shell 命令，")
                    .append("Windows 下为 cmd，working_directory 相对会话工作区根目录）是受控操作：");
            if (fromWechat) {
                sb.append("本次是微信通道发来的正常聊天消息（不是定时任务触发），用户正在微信里，")
                        .append("无法响应应用内的审批卡片，操作会按微信通道的设置自动放行或被直接拒绝，")
                        .append("既不会弹出审批卡片也不会等待用户——请正常回复用户，需要调用工具时直接调用，")
                        .append("不要在回复里声称正在等待批准或请求批准；");
            } else {
                sb.append("本次是定时任务的后台触发回合，没有人在审批卡片前，操作会按该任务的配置自动放行或被直接拒绝，")
                        .append("既不会弹出审批卡片也不会等待用户——请直接调用工具，不要在回复里声称正在等待批准或请求批准；");
            }
            sb.append("被拒绝的操作不会执行，请勿反复重试同一次调用。");
        } else {
            sb.append("write_file（写入/覆盖文本文件）、edit_file（精确替换内容）与 execute（执行 shell 命令，")
                    .append("Windows 下为 cmd，working_directory 相对会话工作区根目录）是受控操作：")
                    .append("调用时会向用户展示操作详情并等待批准（允许一次 / 本会话此类操作允许 / 拒绝），")
                    .append("被拒绝或超时未响应的操作不会执行，请勿反复重试同一次调用。");
        }
        sb.append("普通文件读写请优先使用文件工具。")
                .append("如果任务要求把成果写到文件，必须实际调用 write_file 完成写入，不要只在回复里贴出内容；")
                .append("文件操作没有记忆或缓存：即使之前写过同一文件，每一次都必须当轮重新调用工具，")
                .append("并在收到工具返回的「已写入」回执后才能告知用户成功；未调用工具就宣称已写入是严重错误。");
        return sb.toString();
    }

    /** 工作区协作指令文件名：厂商中立约定（与 ~/.agents/skills 同源的 .agents 家族），不绑定任何厂商 */
    public static final String INSTRUCTION_FILE = "AGENTS.md";
    /** 指令注入上限（字符）：防个别超大说明文件把系统提示撑爆，超长截断保头部 */
    private static final int INSTRUCTION_MAX_CHARS = 20000;

    /**
     * 工作区级协作指令（AGENTS.md）：会话工作区根目录优先，未设置会话工作区时读全局主工作区根目录的。
     * 每回合现读不缓存，改动即时生效；超长截断保头部（原始长度记运行日志）；文件不存在/读取失败返回空串不阻断回合。
     */
    public String instructionNote(String conversationId) {
        Path root = conversationWorkspace(conversationId);
        if (root == null) {
            root = allowedRoots.get(0);
        }
        Path file = root.resolve(INSTRUCTION_FILE);
        if (!Files.isRegularFile(file)) {
            return "";
        }
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("工作区指令文件读取失败，本回合不注入：file={}", file, e);
            return "";
        }
        String text = raw.strip();
        if (text.isEmpty()) {
            return "";
        }
        String tail = "";
        int original = text.length();
        if (original > INSTRUCTION_MAX_CHARS) {
            text = text.substring(0, INSTRUCTION_MAX_CHARS);
            tail = "（指令文件过长已截断：原始 " + original + " 字符，保留前 " + INSTRUCTION_MAX_CHARS
                    + " 字符，只依据保留内容工作）";
            log.info("工作区指令文件超长已截断：file={}, originalChars={}, keptChars={}",
                    file, original, INSTRUCTION_MAX_CHARS);
        }
        return "以下是本会话工作区根目录下 " + INSTRUCTION_FILE + "（" + file + "）中的项目协作指令，请在工作中遵循；"
                + "与用户最新明确要求冲突时，以用户要求为准：\n" + text + (tail.isEmpty() ? "" : "\n" + tail);
    }

    /** 会话作用域的框架文件工具：沙箱 = 主工作区 + 白名单 + 本会话授权，write/edit 需审批 */
    public FilesystemTool toolsFor(String conversationId, OpRequestSink sink) {
        return routingTools(() -> allowedRootsFor(conversationId), sink, () -> conversationId);
    }

    /** 动态作用域（编排者）：每次工具调用解析当前协作目标会话，建群后切目标、群内撤销立即生效 */
    public FilesystemTool toolsFor(Supplier<String> conversationId, OpRequestSink sink) {
        return routingTools(() -> allowedRootsFor(conversationId.get()), sink, conversationId);
    }

    /** 注册 shell 命令工具（execute）：working_directory 相对会话生效主根解析（会话工作区优先），默认 300 秒超时，需审批。
     *  LocalFilesystemWithShell 构造时固定 shellCwd，而会话工作区随编排目标动态切换——执行时按当前会话现建（轻对象） */
    public void registerShellTool(Toolkit toolkit, Supplier<String> conversationId, OpRequestSink sink) {
        toolkit.registerTool(new GatedShellTool(
                cid -> new ShellExecuteTool(new LocalFilesystemWithShell(Paths.get(primaryRootFor(cid)))),
                conversationId, sink, appLog, this::stashShellOutput));
    }

    /** 注册 delete_file 工具：沙箱内文件/空目录永久删除，独立授权类型（OP_FILE_DELETE） */
    public void registerDeleteTool(Toolkit toolkit, Supplier<String> conversationId, OpRequestSink sink) {
        new GatedDeleteTool(() -> allowedRootsFor(conversationId.get()), conversationId, sink, appLog)
                .register(toolkit);
    }

    private FilesystemTool routingTools(Supplier<List<Path>> rootsSupplier, OpRequestSink sink,
                                        Supplier<String> conversationId) {
        AbstractFilesystem routing = (AbstractFilesystem) Proxy.newProxyInstance(
                WorkspaceFileTools.class.getClassLoader(), new Class<?>[]{AbstractFilesystem.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        // 不能对 proxy 反射调用 Object 方法（会重回 handler 无限递归爆栈）；接口代理只会分派这三个
                        return switch (method.getName()) {
                            case "equals" -> proxy == args[0];
                            case "hashCode" -> System.identityHashCode(proxy);
                            default -> "RoutingFilesystem@" + System.identityHashCode(proxy);
                        };
                    }
                    Object denied = gateIfControlled(method.getName(), args, sink, conversationId);
                    if (denied != null) {
                        return denied;
                    }
                    List<Path> roots = rootsSupplier.get();
                    Path target = targetPathOf(method.getName(), args);
                    try {
                        return method.invoke(filesystemFor(roots, target), args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        // 不接住会让代理包成 UndeclaredThrowableException，模型只看到异常类名看不懂原因；
                        // 转成可读文本（受检异常取原因消息，无消息退回类名）
                        Throwable c = e.getCause() == null ? e : e.getCause();
                        String msg = c.getMessage() == null || c.getMessage().isBlank()
                                ? c.getClass().getSimpleName() + "（" + method.getName() + " 执行失败）"
                                : c.getMessage();
                        try {
                            appLog.record("error", conversationId.get(), null,
                                    "文件工具 " + method.getName() + " 失败：" + ToolResultText.truncate(msg, 2000));
                        } catch (Exception ignored) {
                            // 日志失败不影响工具结果返回
                        }
                        if (c instanceof RuntimeException re) {
                            throw re;
                        }
                        throw new RuntimeException(msg, c);
                    }
                });
        return new FilesystemTool(routing);
    }

    /**
     * write/edit 为受控操作：先经审批（弹卡片阻塞等用户决定），未批准直接返回 fail 结果不落盘。
     * 返回 null 表示非受控操作或已获批准，继续正常调用。
     */
    private Object gateIfControlled(String method, Object[] args, OpRequestSink sink,
                                    Supplier<String> conversationId) {
        if (sink == null) {
            return null;
        }
        String opType;
        String target;
        String detail;
        switch (method) {
            case "write" -> {
                opType = OperationGrant.OP_WRITE;
                target = strArg(args, 1);
                detail = strArg(args, 2);
            }
            case "edit" -> {
                // 框架死循环防线：harness 的 countOccurrences 用「indexOf 命中即从命中处继续」计数，
                // old_string 为空串时 indexOf("", from) 永远返回 from 本身、步长为 0，整线程 100% CPU
                // 永久空转（工具 120 分钟超时也救不了——紧密循环不响应中断）。模型偶尔想「在开头插入」
                // 就传空串，这里在审批之前直接拦下并给出正确做法，不让 doomed 调用进审批链
                String old = strArg(args, 2);
                if (old == null || old.isEmpty()) {
                    appLog.record("error", conversationId.get(), null,
                            "edit_file 已拦截：old_string 为空会触发框架死循环（模型想插入内容应改用 write_file 或带锚定原文）");
                    return EditResult.fail("edit_file 的 old_string 不能为空。要插入新内容请改用 write_file 重写全文，"
                            + "或在 old_string 中给出要锚定的具体原文（new_string 可在锚定文本基础上增删）");
                }
                opType = OperationGrant.OP_EDIT;
                target = strArg(args, 1);
                detail = "原文：\n" + old + "\n改为：\n" + strArg(args, 3);
            }
            default -> {
                return null;
            }
        }
        if (sink.request(opType, target, detail, null)) {
            // 批准后的写入前快照：write 需对比写入前后（diff 卡片）；edit 用 old/new 参数即可，无需前像
            if (OperationGrant.OP_WRITE.equals(opType)) {
                stashPreWrite(conversationId.get(), args);
            }
            return null;
        }
        return OperationGrant.OP_EDIT.equals(opType)
                ? EditResult.fail("用户未批准本次修改，文件未被更改。请尊重用户的决定，"
                        + "不要原样重复提交；调整方案后确有必要时可再次发起审批。")
                : WriteResult.fail("用户未批准本次写入，文件未被写入。请尊重用户的决定，"
                        + "不要原样重复提交；调整方案后确有必要时可再次发起审批。");
    }

    private String strArg(Object[] args, int index) {
        return args != null && args.length > index && args[index] instanceof String s ? s : null;
    }

    // —— 写入前快照（diff 卡片用） ——

    /** 快照上限条数：防长会话内存堆积；ReAct 工具调用串行，take 顺序与 stash 顺序天然一致 */
    private static final int SNAPSHOT_MAX = 64;
    /** 只给 ≤256KB 的既有普通文件存前像：大文件不做 diff，新建文件 diff 即全文新增 */
    private static final long SNAPSHOT_FILE_MAX = 256 * 1024L;

    private final java.util.LinkedHashMap<String, String> preWriteSnapshots = new java.util.LinkedHashMap<>();

    /** write_file 获批后、落盘前存一份现有内容（键=会话id+'\n'+解析后路径），失败静默不影响写入 */
    private void stashPreWrite(String conversationId, Object[] args) {
        try {
            String raw = strArg(args, 1);
            if (raw == null || raw.isBlank() || conversationId == null || conversationId.isBlank()) {
                return;
            }
            Path p = resolveForSnapshot(conversationId, raw);
            if (p == null || !Files.isRegularFile(p) || Files.size(p) > SNAPSHOT_FILE_MAX) {
                return;
            }
            String content = Files.readString(p, java.nio.charset.StandardCharsets.UTF_8);
            synchronized (preWriteSnapshots) {
                String key = conversationId + "\n" + p;
                preWriteSnapshots.remove(key);
                preWriteSnapshots.put(key, content);
                while (preWriteSnapshots.size() > SNAPSHOT_MAX) {
                    preWriteSnapshots.entrySet().iterator().remove();
                }
            }
        } catch (Exception ignored) {
            // 快照失败不影响写入流程
        }
    }

    /**
     * 取走写入前快照（取后即删）：路径解析口径与 stash 相同，同会话同路径才能命中；
     * 无快照返回 null（新建文件/超限/异常，diff 按全文新增处理）。
     */
    public String takePreWrite(String conversationId, String rawPath) {
        if (conversationId == null || rawPath == null || rawPath.isBlank()) {
            return null;
        }
        try {
            Path p = resolveForSnapshot(conversationId, rawPath);
            if (p == null) {
                return null;
            }
            synchronized (preWriteSnapshots) {
                return preWriteSnapshots.remove(conversationId + "\n" + p);
            }
        } catch (Exception e) {
            return null;
        }
    }

    // —— execute 输出暂存（运行命令卡片用） ——

    /** execute 最近一次输出的会话级暂存：普通 @Tool 返回值不经过框架结果回调，只能工具侧自行留 handoff；
     *  ReAct 工具调用串行，每次 execute 先清后存，end 上报取走即删 */
    private final java.util.LinkedHashMap<String, String> shellOutputs = new java.util.LinkedHashMap<>();

    /** 存/清某会话最近一次 execute 的原始输出（text 为 null 表示清除，审批被拒时防陈旧残留） */
    public void stashShellOutput(String conversationId, String text) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        synchronized (shellOutputs) {
            if (text == null) {
                shellOutputs.remove(conversationId);
            } else {
                shellOutputs.put(conversationId, text);
            }
        }
    }

    /** 取走某会话最近一次 execute 的原始输出（取后即删），无则 null */
    public String takeShellOutput(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        synchronized (shellOutputs) {
            return shellOutputs.remove(conversationId);
        }
    }

    /** 快照键的路径解析：剥 /C:/ 前缀形态，相对路径落主工作区（与写入路由同口径） */
    private Path resolveForSnapshot(String conversationId, String raw) {
        String t = raw.trim();
        if (t.startsWith("/")) {
            t = t.substring(1);
        }
        Path p;
        try {
            p = Paths.get(t);
        } catch (Exception e) {
            return null;
        }
        if (!p.isAbsolute()) {
            List<Path> roots = allowedRootsFor(conversationId);
            if (roots.isEmpty()) {
                return null;
            }
            p = roots.get(0).resolve(t);
        }
        return p.normalize();
    }

    /**
     * 按盘符选择文件系统实例：框架的 LocalFilesystem 在 Windows 上跨盘符访问
     * additionalRoots 会因 cwd.relativize 抛「other has different root」（SANDBOXED 模式
     * 则把外部目录当沙箱内相对路径解析而不可达），因此为每个涉及到的盘符各建一个
     * cwd 落在该盘的实例。target 为绝对路径时按其盘符路由；相对路径始终落主工作区。
     */
    private AbstractFilesystem filesystemFor(List<Path> roots, Path target) {
        Path primary = roots.get(0);
        if (target != null && !driveOf(target).equals(driveOf(primary))) {
            List<Path> driveRoots = roots.stream().filter(r -> driveOf(r).equals(driveOf(target))).toList();
            if (!driveRoots.isEmpty()) {
                return buildFilesystem(driveRoots);
            }
        }
        List<Path> sameDrive = roots.stream().skip(1).filter(r -> driveOf(r).equals(driveOf(primary))).toList();
        return buildFilesystem(primary, sameDrive);
    }

    /** buildFilesystem 的单列表入口：第一个元素是 project（cwd），其余是 additionalRoots */
    private AbstractFilesystem buildFilesystem(Path project, List<Path> additional) {
        return new LocalFilesystemSpec()
                .project(project)
                .projectWritable(true)
                .additionalRoots(additional)
                .toFilesystem(project, null);
    }

    private AbstractFilesystem buildFilesystem(List<Path> roots) {
        return buildFilesystem(roots.get(0), roots.subList(1, roots.size()));
    }

    /**
     * 从工具调用参数里解析路由目标：只看 path 参数位（args[0] 是 RuntimeContext，其余方法 path 固定在
     * args[1]，仅 move 是 args[1]+args[2]）——正文/内容参数里的「D:\xxx」不能参与路由，
     * 否则提到该路径的写入会被错误路由到那个盘。支持模型回传的 /C:/... 前缀形态，
     * 剥离后回写 args，保证框架拿到的路径与路由判断一致。找不到绝对路径返回 null（按相对路径走主工作区）。
     */
    private Path targetPathOf(String method, Object[] args) {
        if (args == null || args.length < 2) return null;
        Path first = normalizeArg(args, 1);
        if ("move".equals(method)) {
            Path second = normalizeArg(args, 2);
            if (first == null) first = second;
        }
        return first;
    }

    /** 解析单个路径参数并原地回写剥离后的形态 */
    private Path normalizeArg(Object[] args, int index) {
        if (!(args[index] instanceof String s)) return null;
        String t = s.trim();
        if (t.startsWith("/")) t = t.substring(1);
        if (t.length() >= 2 && t.charAt(1) == ':') {
            try {
                args[index] = t;
                return Paths.get(t);
            } catch (Exception ignored) {
                // 非法路径参数交给框架按原样处理并报错
            }
        }
        return null;
    }

    /** 路径的盘符标识（Windows 大小写不敏感；非盘符路径归到空串） */
    private String driveOf(Path p) {
        Path root = p.toAbsolutePath().getRoot();
        return root == null ? "" : root.toString().toUpperCase();
    }
}
