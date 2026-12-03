package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.common.SqlitePaths;
import com.guyu.agentteam.common.Str;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.repository.AgentRepository;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.SkillFilter;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import io.agentscope.core.skill.util.SkillFileSystemHelper;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 智能体技能接入的单一入口。技能按 Agent Skills 开放标准格式存放（文件夹 + SKILL.md
 * frontmatter name/description + 辅助文件），扫描根按优先级：
 * 正本 ~/.agents/skills（我们创建/导入的都落这里，厂商中立约定位置）
 * → ~/.claude/skills → ~/.cursor/skills → ~/.gemini/skills（厂商目录，存在才扫，原地改删）。
 * 同名技能（frontmatter name）按优先级遮蔽。绑定存技能目录名（skillId），构建 ReActAgent
 * 时经 {@link #applySkills} 挂上 DynamicSkillMiddleware——框架每次调用前重读目录，改技能即时生效。
 */
@Service
public class SkillSupport {

    /** 一个技能扫描根：目录 + 来源标识 + 展示名 */
    public record SkillRoot(Path dir, String source, String label) {
    }

    private final Path canonicalDir;
    private final AgentRepository agents;

    public SkillSupport(AgentRepository agents,
                        @Value("${spring.datasource.url}") String datasourceUrl) {
        this.agents = agents;
        SqlitePaths.dbFile(datasourceUrl); // 校验数据源路径可用性（保持与既有行为一致）
        this.canonicalDir = Path.of(System.getProperty("user.home"), ".agents", "skills");
    }

    @PostConstruct
    void init() throws IOException {
        Files.createDirectories(canonicalDir);
    }

    /** 正本目录：新建/导入的技能固定落这里 */
    public Path canonicalDir() {
        return canonicalDir;
    }

    /** 技能扫描根（优先级从高到低）：不存在的根由调用方跳过 */
    public List<SkillRoot> roots() {
        String home = System.getProperty("user.home");
        return List.of(
                new SkillRoot(canonicalDir, "agents", "正本"),
                new SkillRoot(Path.of(home, ".claude", "skills"), "claude", "Claude"),
                new SkillRoot(Path.of(home, ".cursor", "skills"), "cursor", "Cursor"),
                new SkillRoot(Path.of(home, ".gemini", "skills"), "gemini", "Gemini"),
                new SkillRoot(Path.of(home, ".dsh", "skills"), "dsh", "DSH"));
    }

    /**
     * 每次调用新建多根仓库实例：仓库内部会缓存目录快照且不感知外部文件改动，
     * 单例会让界面新建/编辑的技能永远进不了运行时注入；目录很小，重建开销可忽略
     */
    public AgentSkillRepository repository() {
        List<AgentSkillRepository> children = new ArrayList<>();
        for (SkillRoot root : roots()) {
            if (Files.isDirectory(root.dir())) {
                children.add(new FileSystemSkillRepository(root.dir(), true, root.source(), true));
            }
        }
        return new MultiRootSkillRepository(children);
    }

    /** 逗号分隔存储转列表 */
    public static List<String> parseIds(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** 智能体绑定了技能，或存在全局技能时才挂载；都没有则不加任何 builder 调用，行为与从前一致 */
    public void applySkills(ReActAgent.Builder builder, Agent agent) {
        List<String> ids = new ArrayList<>(parseIds(agent.getSkillIds()));
        for (String g : globalSkillIds()) {
            if (!ids.contains(g)) ids.add(g);
        }
        if (ids.isEmpty()) return;
        // 框架按 frontmatter 的 name（而非目录名）过滤与加载，绑定的目录 ID 需翻译成 name
        List<String> names = new ArrayList<>();
        for (String id : ids) {
            AgentSkill s = loadQuietly(id);
            if (s != null && !Str.isBlank(s.getName())) names.add(s.getName());
        }
        if (names.isEmpty()) return;
        builder.skillRepository(repository())
                .skillFilter(SkillFilter.only(names.toArray(String[]::new)))
                .dynamicSkillsEnabled(true);
    }

    /** 全局技能集合：任一根目录下 scope.json 标记 global 的技能，对所有智能体生效（目录名按优先级去重） */
    public Set<String> globalSkillIds() {
        Set<String> globals = new HashSet<>();
        Set<String> seen = new HashSet<>();
        for (SkillRoot root : roots()) {
            if (!Files.isDirectory(root.dir())) continue;
            try (Stream<Path> dirs = Files.list(root.dir())) {
                for (Path d : dirs.filter(Files::isDirectory)
                        .filter(d -> Files.isRegularFile(d.resolve("SKILL.md")))
                        .filter(this::isGlobalDir).toList()) {
                    String name = d.getFileName().toString();
                    if (seen.add(name)) {
                        globals.add(name);
                    }
                }
            } catch (IOException e) {
                // 目录不存在/读取失败跳过该根
            }
        }
        return globals;
    }

    /** 目录内 scope.json 标记了全局（坏 JSON 按非全局容忍） */
    private boolean isGlobalDir(Path dir) {
        Path scope = dir.resolve("scope.json");
        if (!Files.isRegularFile(scope)) return false;
        try {
            return Json.mapper().readTree(Files.readString(scope))
                    .path("global").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    /** 按目录名解析技能所在根：优先级从高到低找第一个存在的，找不到回落正本（新建路径用） */
    public Path dirOf(String dirName) {
        for (SkillRoot root : roots()) {
            Path d = root.dir().resolve(dirName);
            if (Files.isDirectory(d)) return d;
        }
        return canonicalDir.resolve(dirName);
    }

    /** 目录名 → 所在根（按 dirOf 的优先级解析结果逆查，找不到回落正本） */
    public SkillRoot rootOf(String dirName) {
        Path resolved = dirOf(dirName).toAbsolutePath().normalize();
        for (SkillRoot root : roots()) {
            if (root.dir().toAbsolutePath().normalize().equals(resolved.getParent())) {
                return root;
            }
        }
        return roots().get(0);
    }

    /** 目录名 → 来源标识 */
    public String sourceOf(String dirName) {
        return rootOf(dirName).source();
    }

    /** 目录名 → 来源展示名 */
    public String sourceLabelOf(String dirName) {
        return rootOf(dirName).label();
    }

    /** 解析失败的技能（如手改坏 frontmatter）返回 null，不阻断其余技能挂载 */
    public AgentSkill loadQuietly(String skillId) {
        for (SkillRoot root : roots()) {
            Path d = root.dir().resolve(skillId);
            if (!Files.isRegularFile(d.resolve("SKILL.md"))) continue;
            try {
                return SkillFileSystemHelper.loadSkillFromDirectory(d, root.source());
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /** 绑定了指定技能的智能体名（删除校验、列表计数用） */
    public List<String> boundAgentNames(String skillId) {
        List<String> names = new ArrayList<>();
        for (Agent a : agents.findByOrderByCreatedAtAsc()) {
            if (parseIds(a.getSkillIds()).contains(skillId)) names.add(a.getName());
        }
        return names;
    }
}
