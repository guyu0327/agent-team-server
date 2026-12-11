package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.entity.ConversationFileGrant;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.repository.ConversationFileGrantRepository;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.service.tool.WorkspaceFileTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * 工作区目录布局升级（每版只跑一次，app_settings 打标记）：
 * v1) 根目录散落的智能体产物/接收文件统一迁入 files/；网站登录态从 browser/ 挪进独立的 browser-state/；
 * v2) QQ/微信接收目录从 files/ 回到根目录（与 files/ 同级，便于用户在文件管理里直接查看清理）；
 * 每版同步改写 messages.attachments 与 conversation_file_grants 里的旧绝对路径，
 * 历史消息附件与已授权文件引用不失效。
 * 幂等：文件搬移对已完成的步骤天然跳过，路径改写只认旧布局形态，中途失败重启可续跑。
 */
@Service
public class WorkspaceLayoutMigration {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceLayoutMigration.class);

    /** 迁移完成标记（app_settings 键值） */
    private static final String KEY_MIGRATED = "workspace.migrated.v1";
    /** v2 迁移完成标记：QQ/微信接收目录回到根目录 */
    private static final String KEY_MIGRATED_V2 = "workspace.migrated.v2";
    /** v3 修复标记：正文/工具活动 JSON 里的旧根路径补改写（此前只改了附件与授权两处） */
    private static final String KEY_REPAIRED_V3 = "workspace.repaired.v3";

    /** 保留在根目录的固定目录：三类截图/生图 + files、browser-state 与两个通道接收目录 */
    private static final Set<String> KEEP_DIRS = Set.of(
            "browser", "computer", "generated", "files", "browser-state", "QQ接收", "微信接收");

    /** v2 迁回根目录的通道接收目录 */
    private static final Set<String> RECEIVE_DIRS = Set.of("QQ接收", "微信接收");

    private final WorkspaceFileTools fileTools;
    private final SettingsStore store;
    private final MessageRepository messages;
    private final ConversationFileGrantRepository grants;

    public WorkspaceLayoutMigration(WorkspaceFileTools fileTools, SettingsStore store,
                                    MessageRepository messages, ConversationFileGrantRepository grants) {
        this.fileTools = fileTools;
        this.store = store;
        this.messages = messages;
        this.grants = grants;
    }

    /** 启动完成后执行；失败只记日志不阻断应用，下次启动续跑 */
    @EventListener(ContextRefreshedEvent.class)
    public void migrateIfNeeded() {
        try {
            run();
        } catch (Exception e) {
            log.warn("工作区目录迁移失败（下次启动重试）：{}", e.toString(), e);
        }
    }

    synchronized void run() throws IOException {        Path root = Path.of(fileTools.primaryRoot());
        if (store.read(KEY_MIGRATED) == null) {
            migrateV1(root);
            store.write(KEY_MIGRATED, "1");
        }
        if (store.read(KEY_MIGRATED_V2) == null) {
            migrateV2(root);
        }
        repairV3(root);
    }

    /**
     * v3 库内引用修复：历史迁移只改写了消息附件与文件授权两处，消息正文（生图 ![image](路径)）
     * 与工具活动 JSON 里的旧主根路径漏改，换根后旧消息缩略图 400。以记录的上一主根为源
     * （未记录时回退默认数据目录根），重跑一次带护栏的引用改写。
     */
    private void repairV3(Path root) {
        if (store.read(KEY_REPAIRED_V3) != null) {
            return;
        }
        String stored = store.read(WorkspaceFileTools.KEY_ROOT_PREVIOUS);
        Path prev = stored != null && !stored.isBlank()
                ? Paths.get(stored).toAbsolutePath().normalize()
                : fileTools.defaultWorkspaceRoot().toAbsolutePath().normalize();
        try {
            if (!prev.equals(root)) {
                fileTools.rewriteReferences(prev, root);
                log.info("库内引用修复（v3）：{} -> {}", prev, root);
            }
        } catch (Exception e) {
            log.warn("库内引用修复失败（下次启动重试）：{}", e.toString(), e);
            return;
        }
        store.write(KEY_REPAIRED_V3, "1");
    }

    private void migrateV1(Path root) throws IOException {
        // 1. 登录态独立目录（浏览器截图与登录态分离）
        boolean movedState = false;
        Path oldState = root.resolve("browser").resolve("storage-state.json");
        Path newState = root.resolve("browser-state").resolve("storage-state.json");
        if (Files.exists(oldState)) {
            Files.createDirectories(newState.getParent());
            Files.move(oldState, newState, StandardCopyOption.REPLACE_EXISTING);
            movedState = true;
        }

        // 2. 根目录散落文件/目录统一迁入 files/；重名冲突或被占用（如程序运行中产出）的留在原地
        Path filesDir = root.resolve("files");
        Files.createDirectories(filesDir);
        Set<String> moved = new LinkedHashSet<>();
        try (Stream<Path> list = Files.list(root)) {
            for (Path p : list.toList()) {
                String name = p.getFileName().toString();
                if (KEEP_DIRS.contains(name) || name.startsWith(".")) {
                    continue;
                }
                Path target = filesDir.resolve(name);
                if (Files.exists(target)) {
                    continue;
                }
                try {
                    Files.move(p, target);
                    moved.add(name);
                } catch (IOException ignored) {
                    // 搬不动的下次启动重试
                }
            }
        }

        // 3. 数据库引用同步改写（消息附件、会话文件授权）
        final boolean stateMoved = movedState;
        long fixedMsgs = fixAttachments(root, raw -> rewritten(raw, root, moved, stateMoved));
        long fixedGrants = fixGrants(root, raw -> rewritten(raw, root, moved, stateMoved));
        log.info("工作区目录迁移完成：{} 个文件/目录迁入 files/，登录态挪入 browser-state/，改写 {} 条消息附件与 {} 条文件授权",
                moved.size(), fixedMsgs, fixedGrants);
    }

    /** v2：QQ/微信接收目录从 files/ 回到根目录（与 files/ 同级，便于用户直接查看），同步改写库内引用 */
    private void migrateV2(Path root) throws IOException {
        Set<String> moved = new LinkedHashSet<>();
        boolean allSettled = true;
        for (String name : RECEIVE_DIRS) {
            Path src = root.resolve("files").resolve(name);
            Path dst = root.resolve(name);
            if (!Files.exists(src)) {
                // 从未在 files/ 里（全新安装或已迁走）：确保根目录有目录，通道首次收文件直接落这里
                Files.createDirectories(dst);
                continue;
            }
            if (Files.exists(dst)) {
                // 目标已存在：上次部分迁移的半成品继续并入（重名跳过不覆盖），搬空删掉 src 才算完成；
                // 没搬完必须置脏不写标记——否则已搬子项的引用改写被跳过、重跑又被「dst 非空」短路，永久断链
                if (!moveChildren(src, dst, name, moved)) {
                    allSettled = false;
                }
                continue;
            }
            try {
                Files.move(src, dst);
                moved.add(name);
            } catch (IOException e) {
                allSettled = false; // 被占用搬不动：不打标记，下次启动续跑
            }
        }
        if (!moved.isEmpty()) {
            long fixedMsgs = fixAttachments(root, raw -> rewrittenToRoot(raw, root, moved));
            long fixedGrants = fixGrants(root, raw -> rewrittenToRoot(raw, root, moved));
            log.info("通道接收目录迁回根目录：{}，改写 {} 条消息附件与 {} 条文件授权", moved, fixedMsgs, fixedGrants);
        }
        // 全部就绪（已迁走或从未在 files/ 里）才写标记；有目录没搬动的留给下次启动
        if (allSettled) {
            store.write(KEY_MIGRATED_V2, "1");
        }
    }

    /** 目录是否为空；读不了按非空处理（不动它） */
    private boolean isEmptyDir(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.findAny().isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    /** src 目录并入 dst：逐个搬子项（重名跳过），搬空删掉 src 才算完成；返回是否全部完成 */
    private boolean moveChildren(Path src, Path dst, String name, Set<String> moved) {
        try (Stream<Path> list = Files.list(src)) {
            for (Path child : list.toList()) {
                Path target = dst.resolve(child.getFileName().toString());
                if (Files.exists(target)) {
                    continue;
                }
                try {
                    Files.move(child, target);
                } catch (IOException e) {
                    return false; // 有子项搬不动：不置完成，下次启动续跑
                }
            }
        } catch (IOException e) {
            return false;
        }
        try {
            Files.delete(src);
        } catch (IOException ignored) {
            return false; // src 删不掉：视为未完成，下次启动续跑
        }
        moved.add(name);
        return true;
    }

    /** v2 旧路径改写：files/QQ接收|微信接收/... → 根目录同名目录/...；不认识的原样返回 */
    private String rewrittenToRoot(String raw, Path root, Set<String> moved) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        Path p;
        try {
            p = Paths.get(raw).toAbsolutePath().normalize();
        } catch (Exception e) {
            return raw;
        }
        if (!p.startsWith(root)) {
            return raw;
        }
        Path rel = root.relativize(p);
        if (rel.getNameCount() < 2 || !rel.getName(0).toString().equals("files")
                || !moved.contains(rel.getName(1).toString())) {
            return raw;
        }
        return root.resolve(rel.subpath(1, rel.getNameCount())).toString();
    }

    /** 旧布局绝对路径改写到新布局；不认识（非根目录内/未搬移/已是新布局）的原样返回 */
    private String rewritten(String raw, Path root, Set<String> moved, boolean movedState) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        Path p;
        try {
            p = Paths.get(raw).toAbsolutePath().normalize();
        } catch (Exception e) {
            return raw;
        }
        if (!p.startsWith(root)) {
            return raw;
        }
        Path rel = root.relativize(p);
        if (rel.getNameCount() == 0) {
            return raw;
        }
        String first = rel.getName(0).toString();
        if (movedState && rel.getNameCount() == 2 && first.equals("browser")
                && rel.getName(1).toString().equals("storage-state.json")) {
            return root.resolve("browser-state").resolve("storage-state.json").toString();
        }
        if (!moved.contains(first)) {
            return raw;
        }
        return root.resolve("files").resolve(rel).toString();
    }

    private long fixAttachments(Path root, Function<String, String> rewrite) {
        long fixed = 0;
        for (Message m : messages.findAll()) {
            String json = m.getAttachments();
            if (json == null || json.isBlank()) {
                continue;
            }
            List<Json.Attachment> list = Json.readAttachments(json);
            if (list == null || list.isEmpty()) {
                continue;
            }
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
                messages.save(m);
                fixed++;
            }
        }
        return fixed;
    }

    private long fixGrants(Path root, Function<String, String> rewrite) {
        long fixed = 0;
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
                fixed++;
            } catch (Exception e) {
                log.warn("文件授权路径改写失败（保留旧授权）：{} -> {}", g.getPath(), np);
            }
        }
        return fixed;
    }
}
