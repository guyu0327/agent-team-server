package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.common.SqlitePaths;
import com.guyu.agentteam.common.Str;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.service.tool.WorkspaceFileTools;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.SkillFilter;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import io.agentscope.core.skill.util.SkillFileSystemHelper;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 智能体技能接入的单一入口。技能按 Agent Skills 开放标准格式存放（文件夹 + SKILL.md
 * frontmatter name/description + 辅助文件），扫描根按优先级：
 * 会话工作区根目录下 .agents/skills（会话作用域，存在才扫，运行时注入不进管理页）
 * → 正本 ~/.agents/skills（我们创建/导入的都落这里，厂商中立约定位置）
 * → ~/.claude/skills → ~/.cursor/skills → ~/.gemini/skills → ~/.dsh/skills（厂商目录，存在才扫，原地改删）。
 * 同名技能（frontmatter name）按优先级遮蔽，工作区级最高。绑定存技能目录名（skillId），构建
 * ReActAgent 时经 {@link #applySkillsFor} 挂上 DynamicSkillMiddleware——框架每次调用前重读目录，
 * 改技能即时生效；工作区级技能默认对全体成员启用，scope.json 可整体停用（global:false）或收窄到
 * 指定成员（agents 数组）。
 */
@Service
public class SkillSupport {

    private static final Logger log = LoggerFactory.getLogger(SkillSupport.class);

    /** 一个技能扫描根：目录 + 来源标识 + 展示名 */
    public record SkillRoot(Path dir, String source, String label) {
    }

    /** 工作区级技能来源标识：会话工作区根目录下的 .agents/skills（运行时注入 + 技能页「项目」视图展示） */
    public static final String WORKSPACE_SOURCE = "workspace";

    /** 工作区级技能的展示名（sourceLabel） */
    public static final String WORKSPACE_LABEL = "工作区";

    private final Path canonicalDir;
    private final AgentRepository agents;
    private final WorkspaceFileTools fileTools;

    public SkillSupport(AgentRepository agents, WorkspaceFileTools fileTools,
                        @Value("${spring.datasource.url}") String datasourceUrl) {
        this.agents = agents;
        this.fileTools = fileTools;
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

    /** 技能扫描根（优先级从高到低）：不存在的根由调用方跳过。展示名直接用目录名（.agents/.claude/…），
     *  不用「正本」这类内部叫法——界面上用户看的是徽标，写路径本身最直观 */
    public List<SkillRoot> roots() {
        String home = System.getProperty("user.home");
        return List.of(
                new SkillRoot(canonicalDir, "agents", ".agents"),
                new SkillRoot(Path.of(home, ".claude", "skills"), "claude", ".claude"),
                new SkillRoot(Path.of(home, ".cursor", "skills"), "cursor", ".cursor"),
                new SkillRoot(Path.of(home, ".gemini", "skills"), "gemini", ".gemini"),
                new SkillRoot(Path.of(home, ".dsh", "skills"), "dsh", ".dsh"));
    }

    /**
     * 会话作用域扫描根：会话工作区根目录下的 .agents/skills（存在才扫）排在最前，
     * 同名技能（frontmatter name）遮蔽所有用户级根——项目专用版本优先于全局版本。
     * 其后与 {@link #roots()} 完全一致。
     */
    public List<SkillRoot> rootsFor(String conversationId) {
        List<SkillRoot> all = new ArrayList<>();
        if (conversationId != null && !conversationId.isBlank()) {
            try {
                Path wsSkills = Path.of(fileTools.primaryRootFor(conversationId), ".agents", "skills");
                if (Files.isDirectory(wsSkills)) {
                    all.add(new SkillRoot(wsSkills, WORKSPACE_SOURCE, WORKSPACE_LABEL));
                }
            } catch (Exception e) {
                // 会话工作区路径解析失败不阻断技能挂载，只丢工作区级根
                log.warn("工作区技能根解析失败，本回合跳过工作区级技能：conversation={}", conversationId, e);
            }
        }
        all.addAll(roots());
        return all;
    }

    /**
     * 每次调用新建多根仓库实例：仓库内部会缓存目录快照且不感知外部文件改动，
     * 单例会让界面新建/编辑的技能永远进不了运行时注入；目录很小，重建开销可忽略
     */
    public AgentSkillRepository repository() {
        return repositoryFor(null);
    }

    /** 会话作用域仓库：工作区技能根在最前（见 {@link #rootsFor}），同名按优先级遮蔽 */
    public AgentSkillRepository repositoryFor(String conversationId) {
        List<AgentSkillRepository> children = new ArrayList<>();
        for (SkillRoot root : rootsFor(conversationId)) {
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

    /** 无会话上下文（用户级根）的挂载，见 {@link #applySkillsFor} */
    public void applySkills(ReActAgent.Builder builder, Agent agent) {
        applySkillsFor(null, builder, agent);
    }

    /**
     * 会话作用域挂载：智能体绑定 + 工作区级技能 + 用户级全局技能。都没有则不加任何
     * builder 调用，行为与从前一致。目录 ID 翻译成 frontmatter name 按会话根序进行，
     * 工作区同名技能优先生效。
     */
    public void applySkillsFor(String conversationId, ReActAgent.Builder builder, Agent agent) {
        Set<String> wsSkills = workspaceSkillIds(conversationId, agent == null ? null : agent.getId());
        List<String> ids = new ArrayList<>(parseIds(agent.getSkillIds()));
        for (String g : wsSkills) {
            if (!ids.contains(g)) ids.add(g);
        }
        for (String g : globalSkillIds()) {
            if (!ids.contains(g)) ids.add(g);
        }
        if (ids.isEmpty()) return;
        // 框架按 frontmatter 的 name（而非目录名）过滤与加载，绑定的目录 ID 需翻译成 name；
        // 绑定与工作区可能指向同一 name（遮蔽关系），用 LinkedHashSet 去重
        Set<String> names = new LinkedHashSet<>();
        for (String id : ids) {
            AgentSkill s = loadQuietlyFor(conversationId, id);
            if (s != null && !Str.isBlank(s.getName())) names.add(s.getName());
        }
        if (names.isEmpty()) return;
        builder.skillRepository(repositoryFor(conversationId))
                .skillFilter(SkillFilter.only(names.toArray(String[]::new)))
                .dynamicSkillsEnabled(true);
        if (!wsSkills.isEmpty()) {
            log.info("挂载工作区技能：conversation={}, agent={}, skills={}", conversationId,
                    agent == null ? null : agent.getId(), new ArrayList<>(wsSkills));
        }
    }

    /**
     * 工作区级技能目录名（对指定智能体生效的子集）：放进工作区 .agents/skills 的技能默认
     * 对该会话全体成员生效（免配置），scope.json 可收窄——global:false 整体停用（暂存
     * 不启用的技能），agents 数组只放行列出的智能体；agentId 传 null 表示不过滤成员
     * （展示口径：只要未整体停用就算启用）。
     */
    public Set<String> workspaceSkillIds(String conversationId, String agentId) {
        Set<String> ids = new HashSet<>();
        for (SkillRoot root : rootsFor(conversationId)) {
            if (!WORKSPACE_SOURCE.equals(root.source()) || !Files.isDirectory(root.dir())) continue;
            try (Stream<Path> dirs = Files.list(root.dir())) {
                for (Path d : dirs.filter(Files::isDirectory)
                        .filter(d -> Files.isRegularFile(d.resolve("SKILL.md")))
                        .filter(d -> workspaceSkillActiveFor(d, agentId)).toList()) {
                    ids.add(d.getFileName().toString());
                }
            } catch (IOException e) {
                log.warn("工作区技能目录扫描失败，跳过该根：{}（{}）", root.dir(), e.getMessage(), e);
            }
        }
        return ids;
    }

    /**
     * 工作区技能对指定智能体是否生效。使用范围一个开关：scope.json 缺省/坏 JSON =
     * 全体成员可用；agents 数组存在（无论是否同时标 global:false）= 只放行列出的成员，
     * 空数组 = 无人可用；仅 {"global":false}（旧停用形状，无 agents）= 无人可用。
     */
    public boolean workspaceSkillActiveFor(Path dir, String agentId) {
        Path scope = dir.resolve("scope.json");
        if (!Files.isRegularFile(scope)) return true;
        try {
            var node = Json.mapper().readTree(Files.readString(scope));
            var allow = node.path("agents");
            if (allow.isArray()) {
                if (agentId == null || agentId.isBlank()) return false;
                for (var n : allow) {
                    if (agentId.equals(n.asText())) return true;
                }
                return false;
            }
            return node.path("global").asBoolean(true);
        } catch (Exception e) {
            // 坏 JSON 容忍为未配置（默认全体可用），不阻断技能挂载
            return true;
        }
    }

    /**
     * 工作区技能的使用范围开关位（true = 对全体成员开放）。scope.json 缺省/未配置收窄
     * （无 agents 数组且未标 global:false）/坏 JSON = 全体成员；agents 数组或 global:false
     * 存在 = 收窄（详情页开关关闭，按成员清单生效）。
     */
    public boolean workspaceAllMembers(Path dir) {
        Path scope = dir.resolve("scope.json");
        if (!Files.isRegularFile(scope)) return true;
        try {
            var node = Json.mapper().readTree(Files.readString(scope));
            if (node.path("agents").isArray()) return false;
            return node.path("global").asBoolean(true);
        } catch (Exception e) {
            return true;
        }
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
        return loadQuietlyFor(null, skillId);
    }

    /** 会话作用域版本：按 {@link #rootsFor} 的根序解析，工作区同名目录优先 */
    public AgentSkill loadQuietlyFor(String conversationId, String skillId) {
        for (SkillRoot root : rootsFor(conversationId)) {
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
