package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.service.tool.WorkspaceFileTools;
import jakarta.annotation.PreDestroy;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * 工作区存储占用分析与清理。空间增长几乎全来自「过程截图」与生图：
 * browser/shot_*.png（浏览器自动化每步一张）、computer/shot_*.png（键鼠操控每步一张）、
 * generated/img_*.png（generate_image 落盘）。
 * 所有展示类别均可手动清理：三类截图/生图支持按时间批量删；files/（智能体产物）、
 * QQ接收/、微信接收/（通道收到的素材）按文件挑选删；登录态是单文件（browser-state/
 * storage-state.json），确认后直接删，删后相关网站需重新登录。
 * 自动清理只针对三类截图/生图（守护线程每日检查一次，启动后 1 分钟先查一次）：
 * 开关默认关，删除会弄坏引用被删文件的历史消息查看能力，是否接受由用户在设置页自行开启。
 */
@Service
public class StorageService {

    /** 可清理类别：目录 + 文件名匹配，二者都精确白名单，杜绝误删面扩大 */
    public enum Category {
        BROWSER("browser", "shot_*.png"),
        COMPUTER("computer", "shot_*.png"),
        GENERATED("generated", "img_*.png"),
        /** 智能体文件目录：任意文件名，扫描/清理递归含项目子目录；对外类别名 agentFiles */
        AGENT_FILES("agentFiles", "files", "*"),
        /** QQ 通道接收文件：与 files/ 同级独立目录（不并入，便于用户直接查看），递归扫描 */
        QQ_FILES("qqFiles", "QQ接收", "*"),
        /** 微信通道接收媒体：与 files/ 同级独立目录，递归扫描 */
        WECHAT_FILES("wechatFiles", "微信接收", "*");

        final String dirName;
        /** 对外 API 使用的类别名，默认与目录名相同 */
        final String apiKey;
        final String glob;
        final Predicate<Path> matcher;

        Category(String dirName, String glob) {
            this(dirName, dirName, glob);
        }

        Category(String apiKey, String dirName, String glob) {
            this.apiKey = apiKey;
            this.dirName = dirName;
            this.glob = glob;
            String prefix = glob.substring(0, glob.indexOf('*'));
            String suffix = glob.substring(glob.indexOf('*') + 1);
            this.matcher = p -> {
                String n = p.getFileName().toString();
                return n.startsWith(prefix) && n.endsWith(suffix) && n.length() > prefix.length() + suffix.length();
            };
        }

        /** 任意文件名的「材料类」目录：扫描与清理递归含子目录 */
        boolean nested() {
            return this == AGENT_FILES || this == QQ_FILES || this == WECHAT_FILES;
        }

        static Category of(String key) {
            for (Category c : values()) {
                if (c.apiKey.equals(key)) {
                    return c;
                }
            }
            throw new ApiException(400, "未知的清理类别：" + key);
        }
    }

    /** 单类占用：cleanable=false 的类别只报大小不可清理（前端按 key 走 i18n 文案）；path 为「打开」按钮的目录 */
    public record UsageItem(String key, boolean cleanable, long bytes, long count, Long oldest, Long newest, String path) {
    }

    public record Usage(long totalBytes, List<UsageItem> items) {
    }

    public record CleanupResult(long deleted, long freedBytes, List<String> categories) {
    }

    /** 类别内单个文件明细：文件选择清理用（mtime 毫秒） */
    public record FileEntry(String name, String path, long bytes, long mtime) {
    }

    /** 自动清理检查周期：每小时醒来对一次「今天跑过没」，一天最多跑一次 */
    private static final Duration SWEEP_CHECK_INTERVAL = Duration.ofHours(1);
    /** 启动后延迟首查，避开启动高峰 */
    private static final Duration FIRST_CHECK_DELAY = Duration.ofMinutes(1);

    private final WorkspaceFileTools workspace;
    private final StorageSettingsService settings;

    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "storage-sweeper");
        t.setDaemon(true);
        return t;
    });

    /** 占用扫描线程池：类别数+1 个线程让各类目录全部并发扫，弹窗等待≈最慢单类 */
    private final ExecutorService scanPool = Executors.newFixedThreadPool(Category.values().length + 1, r -> {
        Thread t = new Thread(r, "storage-scan");
        t.setDaemon(true);
        return t;
    });

    public StorageService(WorkspaceFileTools workspace, StorageSettingsService settings) {
        this.workspace = workspace;
        this.settings = settings;
    }

    @EventListener(ContextRefreshedEvent.class)
    public void startSweeper() {
        sweeper.scheduleWithFixedDelay(this::sweepIfDue,
                FIRST_CHECK_DELAY.toMinutes(), SWEEP_CHECK_INTERVAL.toMinutes(), TimeUnit.MINUTES);
    }

    @PreDestroy
    public void stop() {
        sweeper.shutdownNow();
        scanPool.shutdownNow();
    }

    /** 自动清理到期检查：开启且今天没跑过才执行；异常吞掉等下一轮，不让守护线程死掉 */
    private void sweepIfDue() {
        try {
            StorageSettingsService.StorageSettings s = settings.load();
            String today = LocalDate.now().toString();
            if (!s.enabled() || today.equals(s.lastRunDate())) {
                return;
            }
            CleanupResult r = cleanup(allCategoryKeys(), s.retentionDays());
            settings.recordResult(today, r.deleted(), r.freedBytes());
        } catch (Exception ignored) {
        }
    }

    private static List<String> allCategoryKeys() {
        List<String> keys = new ArrayList<>();
        for (Category c : Category.values()) {
            // 自动清理只碰三类过程截图/生图；智能体文件与 QQ/微信接收是劳动成果和素材，只能用户手动清理
            if (c.nested()) {
                continue;
            }
            keys.add(c.dirName);
        }
        return keys;
    }

    /** 可清理项的占用扫描（各类并行扫）；文件不存在或目录为空按 0 计 */
    public Usage usage() {
        Path root = Path.of(workspace.primaryRoot());
        List<Callable<UsageItem>> tasks = new ArrayList<>();
        for (Category c : Category.values()) {
            tasks.add(() -> summarize(c.apiKey, true,
                    listManaged(root, c, null), root.resolve(c.dirName).toString()));
        }
        // 登录态的「打开」给 json 本体（前端用「在文件管理器中定位」展示）；登录态已独立到 browser-state/
        Path stateFile = root.resolve("browser-state").resolve("storage-state.json");
        tasks.add(() -> summarize("loginState", true, List.of(stateFile), stateFile.toString()));
        List<UsageItem> items = new ArrayList<>();
        try {
            for (Future<UsageItem> f : scanPool.invokeAll(tasks)) {
                items.add(f.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            // 单类扫描的 IO 异常已在 listManaged/summarize 内部兜底，走到这里按已完成部分降级展示
        }
        return new Usage(items.stream().mapToLong(UsageItem::bytes).sum(), items);
    }

    /** 单类占用扫描：文件管理前端按类别并行拉取，单类请求互不阻塞，先完成先展示 */
    public UsageItem usageOf(String key) {
        Path root = Path.of(workspace.primaryRoot());
        if ("loginState".equals(key)) {
            Path stateFile = root.resolve("browser-state").resolve("storage-state.json");
            return summarize("loginState", true, List.of(stateFile), stateFile.toString());
        }
        return scanUsage(Category.of(key), root);
    }

    /**
     * 单类占用扫描：walkFileTree 遍历时属性随 visit 返回，每文件只 stat 一次。
     * 文件管理的大头是几千张截图，这里每省一次 stat，弹窗等待就短一截。
     */
    private UsageItem scanUsage(Category c, Path root) {
        Path dir = root.resolve(c.dirName);
        long[] acc = new long[4]; // bytes, count, oldest, newest
        acc[2] = Long.MAX_VALUE;
        if (Files.isDirectory(dir)) {
            try {
                Files.walkFileTree(dir, new java.nio.file.SimpleFileVisitor<>() {
                    @Override
                    public java.nio.file.FileVisitResult visitFile(Path p, java.nio.file.attribute.BasicFileAttributes attrs) {
                        // 非材料类只认直接子文件，与 listManaged 口径一致
                        if (attrs.isRegularFile() && (c.nested() || p.getParent().equals(dir)) && c.matcher.test(p)) {
                            acc[0] += attrs.size();
                            acc[1]++;
                            long mt = attrs.lastModifiedTime().toMillis();
                            acc[2] = Math.min(acc[2], mt);
                            acc[3] = Math.max(acc[3], mt);
                        }
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }

                    @Override
                    public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
                        return java.nio.file.FileVisitResult.CONTINUE; // 单文件取不到就跳过
                    }
                });
            } catch (IOException ignored) {
                // 目录读不了按空处理
            }
        }
        long count = acc[1];
        return new UsageItem(c.apiKey, true, acc[0], count,
                count == 0 ? null : acc[2], count == 0 ? null : acc[3], dir.toString());
    }

    private UsageItem summarize(String key, boolean cleanable, List<Path> files, String openPath) {
        long bytes = files.stream().mapToLong(this::sizeOf).sum();
        Long oldest = files.stream().map(this::mtime).min(Long::compare).orElse(null);
        Long newest = files.stream().map(this::mtime).max(Long::compare).orElse(null);
        return new UsageItem(key, cleanable, bytes, files.size(), oldest, newest, openPath);
    }

    /**
     * 按类别清理：olderThanDays 非空时只删最后修改时间早于天数的文件，空则全删。
     * 逐文件 try 保证单文件失败（被占用等）不中断整批。
     */
    public CleanupResult cleanup(List<String> categoryKeys, Integer olderThanDays) {
        Path root = Path.of(workspace.primaryRoot());
        java.time.Instant cutoff = olderThanDays == null ? null
                : java.time.Instant.now().minus(Duration.ofDays(olderThanDays));
        long freed = 0;
        long deleted = 0;
        List<String> done = new ArrayList<>();
        for (String key : categoryKeys) {
            Category c = Category.of(key);
            List<Path> files = listManaged(root, c, cutoff);
            long catFreed = 0;
            long catDeleted = 0;
            for (Path p : files) {
                try {
                    long size = sizeOf(p);
                    Files.deleteIfExists(p);
                    catFreed += size;
                    catDeleted++;
                } catch (IOException ignored) {
                    // 单文件删不掉（被占用/权限）就留给下一轮
                }
            }
            freed += catFreed;
            deleted += catDeleted;
            if (catDeleted > 0) {
                done.add(c.dirName);
            }
        }
        return new CleanupResult(deleted, freed, done);
    }

    /** 清理量预估：与 cleanup 同口径只扫不删，前端随勾选/天数变化动态展示预计释放量 */
    public CleanupResult estimate(List<String> categoryKeys, Integer olderThanDays) {
        Path root = Path.of(workspace.primaryRoot());
        java.time.Instant cutoff = olderThanDays == null ? null
                : java.time.Instant.now().minus(Duration.ofDays(olderThanDays));
        long freed = 0;
        long deleted = 0;
        List<String> matched = new ArrayList<>();
        for (String key : categoryKeys) {
            Category c = Category.of(key);
            List<Path> files = listManaged(root, c, cutoff);
            freed += files.stream().mapToLong(this::sizeOf).sum();
            deleted += files.size();
            if (!files.isEmpty()) {
                matched.add(c.apiKey);
            }
        }
        return new CleanupResult(deleted, freed, matched);
    }

    /** 类别内文件明细，按大小从大到小（优先暴露占空间的大文件） */
    public List<FileEntry> listFiles(String categoryKey) {
        Category c = Category.of(categoryKey);
        Path root = Path.of(workspace.primaryRoot());
        return listManaged(root, c, null).stream()
                .map(p -> new FileEntry(p.getFileName().toString(), p.toString(), sizeOf(p), mtime(p)))
                .sorted(java.util.Comparator.comparingLong(FileEntry::bytes).reversed())
                .toList();
    }

    /**
     * 按明确文件路径清理：逐条校验必须是某白名单类别目录内的文件（材料类目录允许任意深度，
     * 其余只认直接子文件且命中 glob）或登录态文件本体，不满足的静默跳过，杜绝任意路径删除。
     */
    public CleanupResult cleanupPaths(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            throw new ApiException(400, "请选择要清理的文件");
        }
        Path root = Path.of(workspace.primaryRoot()).normalize();
        Path stateFile = root.resolve("browser-state").resolve("storage-state.json");
        long freed = 0;
        long deleted = 0;
        List<String> cats = new ArrayList<>();
        for (String raw : paths) {
            Path p = Path.of(raw).normalize();
            boolean loginState = p.equals(stateFile);
            Category hit = null;
            if (!loginState) {
                for (Category c : Category.values()) {
                    Path dir = root.resolve(c.dirName);
                    boolean inDir = c.nested()
                            ? p.startsWith(dir)
                            : p.getParent() != null && p.getParent().equals(dir);
                    if (inDir && c.matcher.test(p)) {
                        hit = c;
                        break;
                    }
                }
                if (hit == null) {
                    continue;
                }
            }
            try {
                long size = sizeOf(p);
                if (Files.deleteIfExists(p)) {
                    freed += size;
                    deleted++;
                    String cat = loginState ? "loginState" : hit.apiKey;
                    if (!cats.contains(cat)) {
                        cats.add(cat);
                    }
                }
            } catch (IOException ignored) {
                // 单文件删不掉（被占用/权限）就跳过
            }
        }
        return new CleanupResult(deleted, freed, cats);
    }

    /** 白名单目录内命中 glob 的文件（材料类目录递归含子目录）；有 cutoff 再按修改时间过滤；目录不存在视为空 */
    private List<Path> listManaged(Path root, Category c, java.time.Instant cutoff) {
        Path dir = root.resolve(c.dirName);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Path> out = new ArrayList<>();
        try {
            if (c.nested()) {
                try (Stream<Path> walk = Files.walk(dir)) {
                    walk.filter(Files::isRegularFile).filter(c.matcher).forEach(out::add);
                }
            } else {
                try (Stream<Path> list = Files.list(dir)) {
                    list.filter(Files::isRegularFile).filter(c.matcher).forEach(out::add);
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        if (cutoff != null) {
            long cutoffMs = cutoff.toEpochMilli();
            out.removeIf(p -> mtime(p) >= cutoffMs);
        }
        return out;
    }

    private long sizeOf(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    private long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return System.currentTimeMillis(); // 取不到时间的按新文件处理，宁可不删
        }
    }

    /** 供展示的最旧文件年龄（天）；无文件返回 null */
    public static Long oldestAgeDays(Long oldest) {
        if (oldest == null) {
            return null;
        }
        return Duration.ofMillis(System.currentTimeMillis() - oldest).toDays();
    }
}
