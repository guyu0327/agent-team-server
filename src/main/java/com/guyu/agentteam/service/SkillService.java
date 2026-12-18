package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.common.Str;
import com.guyu.agentteam.dto.AgentRef;
import com.guyu.agentteam.dto.ProjectSkillDto;
import com.guyu.agentteam.dto.ProjectSkillGroupDto;
import com.guyu.agentteam.dto.SkillDetailDto;
import com.guyu.agentteam.dto.SkillSummaryDto;
import com.guyu.agentteam.dto.SkillUpsertRequest;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.ConversationMember;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.repository.ConversationMemberRepository;
import com.guyu.agentteam.repository.ConversationRepository;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.util.SkillFileSystemHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 技能文件管理：data/skills/<skillId>/SKILL.md（frontmatter: name/description + Markdown 正文）。
 * 使用范围存同目录 scope.json（{"global":true}，缺省按非全局处理），删目录即随之清理。
 * 运行时读取走 {@link SkillSupport#repository()}，这里只管目录与文件的增删改查。
 * 工作区技能 ID（ws.<base64url(工作区路径)>.<目录名>）贯穿既有路由：详情/编辑/删除/启停
 * 解码后定位 <工作区>/.agents/skills/<目录名> 原地操作，global 字段与启停转译为「启用/停用」；
 * scope.json 的 agents 数组为成员白名单（默认全体成员可用，按需收窄）。
 */
@Service
public class SkillService {

    private static final Logger log = LoggerFactory.getLogger(SkillService.class);
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-_]{0,63}$");
    private static final String SKILL_FILE = "SKILL.md";
    private static final String SCOPE_FILE = "scope.json";

    private final SkillSupport support;
    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final AgentRepository agents;

    public SkillService(SkillSupport support, ConversationRepository conversations,
                        ConversationMemberRepository members, AgentRepository agents) {
        this.support = support;
        this.conversations = conversations;
        this.members = members;
        this.agents = agents;
    }

    public List<SkillSummaryDto> list() {
        // 框架按 frontmatter 的 name 识别技能（getSkillId() 是 name@source），这里用来源目录关联；
        // 多根扫描按优先级：同名（目录名或 frontmatter name）只展示最高优先级的，被遮蔽的标注 shadowed
        Map<Path, AgentSkill> parsed = new HashMap<>();
        for (AgentSkill s : support.repository().getAllSkills()) {
            s.getOriginDir().ifPresent(p -> parsed.put(p.toAbsolutePath().normalize(), s));
        }
        List<SkillSummaryDto> out = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        Set<String> seenNames = new HashSet<>();
        for (SkillSupport.SkillRoot root : support.roots()) {
            if (!Files.isDirectory(root.dir())) continue;
            try (Stream<Path> dirs = Files.list(root.dir())) {
                for (Path d : dirs.filter(Files::isDirectory).toList()) {
                    String id = d.getFileName().toString();
                    if (!seenIds.add(id)) continue;
                    AgentSkill skill = parsed.get(d.toAbsolutePath().normalize());
                    String name = skill != null && !Str.isBlank(skill.getName()) ? skill.getName() : id;
                    boolean shadowed = seenNames.contains(name);
                    if (!shadowed) seenNames.add(name);
                    SkillSummaryDto summary = toSummary(root, d, skill, shadowed);
                    if (summary != null) out.add(summary);
                }
            } catch (IOException e) {
                // 该根目录不存在/读取失败跳过
            }
        }
        return out.stream().sorted(Comparator.comparing(SkillSummaryDto::name)).toList();
    }

    private SkillSummaryDto toSummary(SkillSupport.SkillRoot root, Path dir, AgentSkill skill, boolean shadowed) {
        String id = dir.getFileName().toString();
        Path file = dir.resolve(SKILL_FILE);
        if (!Files.isRegularFile(file)) return null;
        Long updatedAt = mtimeOf(file);
        return new SkillSummaryDto(id,
                skill != null && !Str.isBlank(skill.getName()) ? skill.getName() : id,
                skill != null && skill.getDescription() != null ? skill.getDescription() : "",
                updatedAt,
                support.boundAgentNames(id).size(),
                isGlobalDir(dir),
                root.source(), root.label(), shadowed);
    }

    /** 工作区技能 ID 前缀：base64url 编码的工作区路径不含点号/斜杠，从左按点切分即可无损解码 */
    private static final String WS_ID_PREFIX = "ws.";

    /** 工作区技能 ID 编码：ws.<base64url(工作区路径)>.<技能目录名>，贯穿详情/编辑/删除/启停既有路由 */
    static String workspaceSkillId(String workspace, String dirName) {
        String b64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(workspace.getBytes(StandardCharsets.UTF_8));
        return WS_ID_PREFIX + b64 + "." + dirName;
    }

    /** 解码工作区技能 ID：返回 [workspacePath, dirName]，非工作区 ID 返回 null；目录名拒绝穿越与分隔符 */
    private static String[] decodeWorkspaceSkillId(String skillId) {
        if (skillId == null || !skillId.startsWith(WS_ID_PREFIX)) return null;
        String rest = skillId.substring(WS_ID_PREFIX.length());
        int dot = rest.indexOf('.');
        if (dot <= 0) return null;
        String dir = rest.substring(dot + 1);
        if (dir.isBlank() || dir.contains("..") || dir.contains("/") || dir.contains("\\") || dir.contains(":")) {
            return null;
        }
        try {
            String ws = new String(Base64.getUrlDecoder().decode(rest.substring(0, dot)), StandardCharsets.UTF_8);
            if (ws.isBlank()) return null;
            return new String[]{ws, dir};
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isWorkspaceSkillId(String skillId) {
        return decodeWorkspaceSkillId(skillId) != null;
    }

    /**
     * 项目技能分组：每个绑定会话工作区的目录一组（工作区 → 群名），扫该目录下
     * .agents/skills。没有技能的组也返回（引导用户放技能）；坏 frontmatter 的目录降级为
     * 文件信息展示（名称回落目录名），不阻断整组。
     */
    public List<ProjectSkillGroupDto> listProjects() {
        Map<String, List<Conversation>> convsByWs = new LinkedHashMap<>();
        for (Conversation c : conversations.findByWorkspaceIsNotNull()) {
            String ws = c.getWorkspace();
            if (ws == null || ws.isBlank()) continue;
            convsByWs.computeIfAbsent(ws, k -> new ArrayList<>()).add(c);
        }
        List<ProjectSkillGroupDto> out = new ArrayList<>();
        for (Map.Entry<String, List<Conversation>> e : convsByWs.entrySet()) {
            Path root = Paths.get(e.getKey()).toAbsolutePath().normalize();
            Path skillsDir = root.resolve(".agents").resolve("skills");
            List<Path> dirs = List.of();
            if (Files.isDirectory(skillsDir)) {
                try (Stream<Path> st = Files.list(skillsDir)) {
                    dirs = st.filter(Files::isDirectory)
                            .filter(d -> Files.isRegularFile(d.resolve(SKILL_FILE))).toList();
                } catch (IOException ignored) {
                    // 目录读取失败按空组返回
                }
            }
            Map<Path, AgentSkill> parsed = new HashMap<>();
            for (Path d : dirs) {
                try {
                    AgentSkill s = SkillFileSystemHelper.loadSkillFromDirectory(d, SkillSupport.WORKSPACE_SOURCE);
                    if (s != null) parsed.put(d.toAbsolutePath().normalize(), s);
                } catch (Exception ignored) {
                    // 坏 frontmatter 降级为文件信息展示
                }
            }
            List<Path> sorted = new ArrayList<>(dirs.stream()
                    .map(d -> d.toAbsolutePath().normalize()).distinct().toList());
            sorted.sort(Comparator.comparing(p -> p.getFileName().toString().toLowerCase()));
            List<ProjectSkillDto> skills = new ArrayList<>();
            for (Path d : sorted) {
                String dirName = d.getFileName().toString();
                AgentSkill s = parsed.get(d);
                skills.add(new ProjectSkillDto(
                        workspaceSkillId(root.toString(), dirName),
                        dirName,
                        s != null && !Str.isBlank(s.getName()) ? s.getName() : dirName,
                        s != null && s.getDescription() != null ? s.getDescription() : "",
                        mtimeOf(d.resolve(SKILL_FILE))));
            }
            String label = root.getFileName() != null ? root.getFileName().toString() : root.toString();
            List<String> convNames = new ArrayList<>();
            for (Conversation c : e.getValue()) {
                if (c.getName() != null && !c.getName().isBlank() && !convNames.contains(c.getName())) {
                    convNames.add(c.getName());
                }
            }
            out.add(new ProjectSkillGroupDto(root.toString(), label, convNames, memberRefs(e.getValue()), skills));
        }
        out.sort(Comparator.comparing(ProjectSkillGroupDto::workspace, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    public SkillDetailDto get(String skillId) {
        Path file = skillFileOf(skillId);
        if (!Files.isRegularFile(file)) throw ApiException.notFound("技能不存在");
        String content = stripFrontmatter(readSafely(file));
        AgentSkill skill = parseQuietly(skillId);
        Path dir = skillDirOf(skillId);
        boolean ws = isWorkspaceSkillId(skillId);
        SkillSupport.SkillRoot root = ws ? null : support.rootOf(skillId);
        // 工作区技能的 global 字段即「使用范围」开关位：true = 对全体成员开放，false = 按成员清单生效
        boolean scopeOn = ws ? support.workspaceAllMembers(dir) : isGlobalDir(dir);
        // 工作区技能附带成员范围信息：候选成员 = 绑定该工作区的群聊成员并集（含主持人），
        // scopeAgents = scope.json 选中的成员（开关关闭时有人选才生效）；用户级技能两者为 null
        List<AgentRef> wsMembers = null;
        List<String> wsScopeAgents = null;
        if (ws) {
            String[] wsParts = decodeWorkspaceSkillId(skillId);
            if (wsParts != null) {
                wsMembers = memberRefs(conversationsForWorkspace(wsParts[0]));
            }
            wsScopeAgents = scopeAgentsOf(dir);
        }
        return new SkillDetailDto(skillId,
                skill != null && !Str.isBlank(skill.getName()) ? skill.getName() : skillId,
                skill != null && skill.getDescription() != null ? skill.getDescription() : "",
                content, mtimeOf(file), scopeOn,
                dir.toAbsolutePath().normalize().toString(), listResources(skillId),
                ws ? SkillSupport.WORKSPACE_SOURCE : root.source(),
                ws ? SkillSupport.WORKSPACE_LABEL : root.label(),
                wsMembers, wsScopeAgents);
    }

    /**
     * 技能目录里的辅助文件清单（相对路径，/ 分隔，排除 SKILL.md 与 scope.json）。
     * 容忍目录缺失/读取失败（返回空清单），供详情接口与 list_skills 工具共用。
     * GitHub 拉下来的技能目录带 .git，属版本库元数据，不算辅助文件。
     */
    public List<String> listResources(String skillId) {
        Path dir = skillDirOf(skillId);
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile)
                    .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> !SKILL_FILE.equals(p) && !SCOPE_FILE.equals(p))
                    .filter(p -> !isVcsMetadata(p))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** 路径任一段为 .git（目录或文件）即版本库元数据 */
    private boolean isVcsMetadata(String relativePath) {
        for (String seg : relativePath.split("/")) {
            if (".git".equals(seg)) return true;
        }
        return false;
    }

    /** 辅助文件数量/单文件大小上限，防止一次安装塞爆技能目录 */
    private static final int RESOURCE_MAX_COUNT = 50;
    private static final int RESOURCE_MAX_CHARS = 200_000;

    /**
     * 写入辅助文件（相对路径 → 文本内容）。路径白名单校验：/ 或 \ 分隔、禁 .. 与绝对路径、
     * 禁 Windows 非法字符与保留文件名；全部校验通过后才落盘（避免半截安装）。
     */
    public void writeResources(String skillId, Map<String, String> files) {
        if (files == null || files.isEmpty()) return;
        if (files.size() > RESOURCE_MAX_COUNT) {
            throw ApiException.badRequest("辅助文件数量超过上限（" + RESOURCE_MAX_COUNT + " 个）");
        }
        Path dir = skillDirOf(skillId);
        List<Map.Entry<Path, String>> pending = new ArrayList<>();
        for (Map.Entry<String, String> e : files.entrySet()) {
            String rel = normalizeResourcePath(e.getKey());
            if (e.getValue() != null && e.getValue().length() > RESOURCE_MAX_CHARS) {
                throw ApiException.badRequest("辅助文件「" + rel + "」超过单文件大小上限");
            }
            Path target = dir.resolve(rel);
            pending.add(Map.entry(target, e.getValue() == null ? "" : e.getValue()));
        }
        try {
            Files.createDirectories(dir);
            for (Map.Entry<Path, String> e : pending) {
                Files.createDirectories(e.getKey().getParent());
                Files.writeString(e.getKey(), e.getValue(), StandardCharsets.UTF_8);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("写入辅助文件失败：" + ex.getMessage(), ex);
        }
    }

    /** 供安装工具在审批前预检辅助文件路径（不落盘），非法直接抛 ApiException */
    public void validateResourcePath(String raw) {
        normalizeResourcePath(raw);
    }

    /** 校验并规范化辅助文件相对路径：反斜杠归一为 /，拒绝穿越、绝对路径与非法字符，返回 / 分隔的相对路径 */
    private String normalizeResourcePath(String raw) {
        String p = raw == null ? "" : raw.trim().replace('\\', '/');
        if (p.isEmpty()) throw ApiException.badRequest("辅助文件路径不能为空");
        if (p.startsWith("/") || p.contains(":")) throw ApiException.badRequest("辅助文件路径必须是相对路径：" + raw);
        if (p.endsWith("/")) throw ApiException.badRequest("辅助文件路径不能以 / 结尾：" + raw);
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw ApiException.badRequest("辅助文件路径非法：" + raw);
            }
            // 结尾点号同样属于 Windows 非法文件名（创建时会丢失末尾点）
            if (seg.matches(".*[<>\"|?*\\p{Cntrl}].*") || seg.endsWith(" ") || seg.endsWith(".")) {
                throw ApiException.badRequest("辅助文件路径含非法字符：" + raw);
            }
            if (SKILL_FILE.equalsIgnoreCase(seg) || SCOPE_FILE.equalsIgnoreCase(seg)) {
                throw ApiException.badRequest("辅助文件不能占用保留文件名：" + raw);
            }
            // Windows 保留设备名（con/prn/aux/nul/com1-9/lpt1-9，带任意扩展名同样命中：con.txt 也非法）
            if (seg.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")) {
                throw ApiException.badRequest("辅助文件路径含 Windows 保留设备名：" + raw);
            }
        }
        return p;
    }

    /** 解析失败的技能（如手改坏 frontmatter）降级为文件信息，不让仓库异常打断 CRUD；工作区技能按其目录现解析 */
    private AgentSkill parseQuietly(String skillId) {
        String[] ws = decodeWorkspaceSkillId(skillId);
        if (ws != null) {
            Path dir = Paths.get(ws[0], ".agents", "skills", ws[1]);
            try {
                return SkillFileSystemHelper.loadSkillFromDirectory(dir, SkillSupport.WORKSPACE_SOURCE);
            } catch (Exception e) {
                return null;
            }
        }
        return support.loadQuietly(skillId);
    }

    /**
     * 使用范围设置。用户级技能：global=true 写 {"global":true}（全局可用），false 删除
     * scope.json（按绑定启用）——agents 参数仅工作区技能使用，此处忽略。
     * 工作区技能（使用范围开关 + 成员清单）：global=true 删除 scope.json（全体成员可用）；
     * global=false 始终写 {"global":false,"agents":[…]}——agents 即选中成员，空数组 =
     * 无人可用（界面「有人选了就算生效，没人选就算不生效」）。
     */
    public void setScope(String skillId, boolean global, List<String> agents) {
        Path dir = skillDirOf(skillId);
        if (!Files.isRegularFile(dir.resolve(SKILL_FILE))) throw ApiException.notFound("技能不存在");
        Path scope = dir.resolve(SCOPE_FILE);
        try {
            if (!isWorkspaceSkillId(skillId)) {
                if (global) {
                    Files.createDirectories(dir);
                    Files.writeString(scope, "{\"global\":true}", StandardCharsets.UTF_8);
                } else {
                    Files.deleteIfExists(scope);
                }
                return;
            }
            if (global) {
                Files.deleteIfExists(scope);
            } else {
                List<String> clean = agents == null ? List.of() : agents.stream()
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .distinct()
                        .toList();
                Map<String, Object> payload = new HashMap<>();
                payload.put("global", false);
                payload.put("agents", clean);
                Files.writeString(scope, Json.mapper().writeValueAsString(payload), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法写入技能使用范围：" + e.getMessage(), e);
        }
    }

    /** 目录内 scope.json 标记了全局（坏 JSON 按非全局容忍） */
    private boolean isGlobalDir(Path dir) {
        Path scope = dir.resolve(SCOPE_FILE);
        if (!Files.isRegularFile(scope)) return false;
        try {
            return Json.mapper().readTree(Files.readString(scope, StandardCharsets.UTF_8))
                    .path("global").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    public SkillDetailDto create(SkillUpsertRequest req) {
        if (req == null || req.skillId() == null || !ID_PATTERN.matcher(req.skillId().trim()).matches()) {
            throw ApiException.badRequest("技能 ID 只能包含小写字母、数字、连字符和下划线，且以字母或数字开头");
        }
        String id = req.skillId().trim();
        Path dir = support.canonicalDir().resolve(id);
        if (Files.exists(dir)) throw ApiException.badRequest("技能 ID 已存在：" + id);
        writeSkillFile(dir, req, true);
        return get(id);
    }

    public SkillDetailDto update(String skillId, SkillUpsertRequest req) {
        Path dir = skillDirOf(skillId);
        if (!Files.isRegularFile(dir.resolve(SKILL_FILE))) throw ApiException.notFound("技能不存在");
        // 工作区技能允许与全局库同名（同名遮蔽是既定语义），重名校验限定在本工作区内；
        // 用户级技能仍与整个技能库查重
        if (isWorkspaceSkillId(skillId) && req != null && req.name() != null && !req.name().isBlank()) {
            String editingId = dir.getFileName().toString();
            for (Map.Entry<String, String> en : workspaceSkillNames(dir.getParent()).entrySet()) {
                if (!en.getKey().equals(editingId) && en.getValue().equals(req.name().trim())) {
                    throw ApiException.badRequest("工作区已存在同名技能「" + req.name().trim() + "」（目录：" + en.getKey() + "）");
                }
            }
        }
        writeSkillFile(dir, req, !isWorkspaceSkillId(skillId));
        return get(skillId);
    }

    /**
     * install_skill 工具（target=workspace）专用：把技能直接写进指定会话工作区 .agents/skills。
     * 工作区路径由服务端按会话解析（不来自请求体）；ID 规则/目录冲突/工作区内同名校验与
     * 全局安装同口径，但允许与全局库同名（工作区版本按优先级遮蔽全局版本）；不写 scope.json
     * ——新装工作区技能默认对该工作区全体成员生效。
     */
    public SkillDetailDto createInWorkspace(String workspace, SkillUpsertRequest req) {
        if (req == null || req.skillId() == null || !ID_PATTERN.matcher(req.skillId().trim()).matches()) {
            throw ApiException.badRequest("技能 ID 只能包含小写字母、数字、连字符和下划线，且以字母或数字开头");
        }
        if (workspace == null || workspace.isBlank()) {
            throw ApiException.badRequest("会话没有可用的工作区");
        }
        String id = req.skillId().trim();
        Path wsRoot = Paths.get(workspace).toAbsolutePath().normalize();
        Path dir = wsRoot.resolve(".agents").resolve("skills").resolve(id);
        if (Files.exists(dir)) throw ApiException.badRequest("工作区已存在同名目录：" + id);
        if (req.name() != null && !req.name().isBlank()) {
            for (Map.Entry<String, String> en : workspaceSkillNames(dir.getParent()).entrySet()) {
                if (en.getValue().equals(req.name().trim())) {
                    throw ApiException.badRequest("工作区已存在同名技能「" + req.name().trim() + "」（目录：" + en.getKey() + "）");
                }
            }
        }
        writeSkillFile(dir, req, false);
        log.info("安装工作区技能：workspace={}, dir={}", wsRoot, id);
        return get(workspaceSkillId(wsRoot.toString(), id));
    }

    /** 从全局技能库把技能目录复制进指定项目工作区（技能页「项目」视图的安装入口） */
    public List<String> installFromLibrary(String workspace, List<String> skillIds) {
        if (workspace == null || workspace.isBlank()) throw ApiException.badRequest("缺少目标工作区");
        Path wsRoot = Paths.get(workspace).toAbsolutePath().normalize();
        if (conversationsForWorkspace(wsRoot.toString()).isEmpty()) {
            throw ApiException.badRequest("目标目录不是已登记的会话工作区：" + workspace);
        }
        if (skillIds == null || skillIds.isEmpty()) throw ApiException.badRequest("未选择要安装的技能");
        List<String> ids = skillIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        if (ids.isEmpty()) throw ApiException.badRequest("未选择要安装的技能");
        if (ids.size() > 20) throw ApiException.badRequest("单次最多安装 20 个技能");
        Path skillsDir = wsRoot.resolve(".agents").resolve("skills");
        Set<String> existingNames = new HashSet<>(workspaceSkillNames(skillsDir).values());
        List<Path> sources = new ArrayList<>();
        for (String id : ids) {
            if (isWorkspaceSkillId(id)) throw ApiException.badRequest("工作区技能无需再安装：" + id);
            Path src = skillDirOf(id);
            if (!Files.isRegularFile(src.resolve(SKILL_FILE))) throw ApiException.notFound("技能不存在：" + id);
            if (Files.exists(skillsDir.resolve(id))) {
                throw ApiException.badRequest("工作区已存在同名目录：" + id + "（如需更新请直接编辑工作区技能）");
            }
            AgentSkill parsed = parseQuietly(id);
            String name = parsed != null && !Str.isBlank(parsed.getName()) ? parsed.getName() : id;
            if (existingNames.contains(name)) {
                throw ApiException.badRequest("工作区已存在同名技能「" + name + "」（同名技能会互相遮蔽）");
            }
            sources.add(src);
        }
        try {
            Files.createDirectories(skillsDir);
            for (Path src : sources) {
                copySkillDir(src, skillsDir.resolve(src.getFileName().toString()));
            }
        } catch (IOException e) {
            throw new IllegalStateException("复制技能目录失败：" + e.getMessage(), e);
        }
        List<String> installed = sources.stream().map(p -> p.getFileName().toString()).toList();
        log.info("从技能库安装工作区技能：workspace={}, skills={}", wsRoot, installed);
        return installed;
    }

    /** 复制技能目录（只复制常规文件、保留相对结构，跳过 scope.json 与 .git 元数据） */
    private void copySkillDir(Path src, Path dst) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String rel = src.relativize(p).toString();
                if (SCOPE_FILE.equals(rel) || isVcsMetadata(rel.replace('\\', '/'))) continue;
                Path target = dst.resolve(rel);
                Files.createDirectories(target.getParent());
                Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** 扫工作区技能目录 → {目录名: frontmatter name}（解析失败按目录名占位），同名判定/冲突预检用 */
    private Map<String, String> workspaceSkillNames(Path skillsDir) {
        Map<String, String> out = new HashMap<>();
        if (!Files.isDirectory(skillsDir)) return out;
        try (Stream<Path> st = Files.list(skillsDir)) {
            for (Path d : st.filter(Files::isDirectory)
                    .filter(d -> Files.isRegularFile(d.resolve(SKILL_FILE))).toList()) {
                String dirName = d.getFileName().toString();
                String name = dirName;
                try {
                    AgentSkill s = SkillFileSystemHelper.loadSkillFromDirectory(d, SkillSupport.WORKSPACE_SOURCE);
                    if (s != null && !Str.isBlank(s.getName())) name = s.getName();
                } catch (Exception ignored) {
                    // 坏 frontmatter 按目录名占位，不阻断
                }
                out.put(dirName, name);
            }
        } catch (IOException ignored) {
            // 目录不可读按空处理
        }
        return out;
    }

    /** install_skill 工具审批前预检用：指定工作区 .agents/skills 下的 {目录名: frontmatter name} */
    public Map<String, String> workspaceSkillNamesIn(String workspace) {
        if (workspace == null || workspace.isBlank()) return Map.of();
        Path skillsDir = Paths.get(workspace).toAbsolutePath().normalize()
                .resolve(".agents").resolve("skills");
        return workspaceSkillNames(skillsDir);
    }

    public void delete(String skillId) {
        Path dir = skillDirOf(skillId);
        if (!Files.isRegularFile(dir.resolve(SKILL_FILE))) throw ApiException.notFound("技能不存在");
        List<String> bound = support.boundAgentNames(skillId);
        if (!bound.isEmpty()) {
            throw ApiException.badRequest("技能正被智能体使用：「" + String.join("、", bound) + "」，请先在智能体里取消勾选");
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new IllegalStateException("删除技能文件失败：" + p, e);
                }
            });
        } catch (IOException e) {
            throw new IllegalStateException("无法删除技能目录：" + e.getMessage(), e);
        }
    }

    /** 写 SKILL.md；dedupAgainstLibrary=true 时与整个技能库查重（用户级技能），工作区技能允许
     *  与全局库同名（遮蔽语义），重名检查由调用方限定在自身工作区 */
    private void writeSkillFile(Path dir, SkillUpsertRequest req, boolean dedupAgainstLibrary) {
        if (req == null || req.name() == null || req.name().isBlank()) {
            throw ApiException.badRequest("技能名称不能为空");
        }
        // 框架解析器要求 frontmatter 必须含非空 name/description，空描述的技能会被整体跳过、无法注入
        if (req.description() == null || req.description().isBlank()) {
            throw ApiException.badRequest("技能描述不能为空：智能体靠它判断是否加载该技能");
        }
        String name = req.name().trim();
        String description = req.description().replace("\n", " ").trim();
        // 框架以 frontmatter name 为技能身份（过滤/load_skill 都按 name 匹配），重名会让绑定串技能
        if (dedupAgainstLibrary) {
            String editingId = dir.getFileName().toString();
            for (SkillSummaryDto other : list()) {
                if (!other.skillId().equals(editingId) && other.name().equals(name)) {
                    throw ApiException.badRequest("技能名称「" + name + "」已被「" + other.skillId() + "」使用，请换一个名字");
                }
            }
        }
        String content = req.content() == null ? "" : req.content().replace("\r\n", "\n");
        String file = "---\nname: " + yaml(name) + "\ndescription: " + yaml(description) + "\n---\n\n" + content;
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(SKILL_FILE), file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("无法写入技能文件：" + e.getMessage(), e);
        }
    }

    /** YAML 双引号转义（解析走框架的 snakeyaml，标准转义即可） */
    private String yaml(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * 剥掉开头的一层或多层 frontmatter，只回传正文（写入时由 writeSkillFile 统一拼接）。
     * 历史版本曾在回显时带出 frontmatter、保存时再拼一层导致叠加，循环剥离可自愈旧文件。
     */
    private static final Pattern FRONTMATTER_HEAD = Pattern.compile("\\A---\\r?\\n.*?\\r?\\n---(?:\\r?\\n|\\z)", Pattern.DOTALL);

    private String stripFrontmatter(String raw) {
        String content = raw == null ? "" : raw.replace("\r\n", "\n");
        Matcher m = FRONTMATTER_HEAD.matcher(content);
        while (m.lookingAt()) {
            // 层与层之间隔着空行，必须先去掉行首空白，否则 \A 锚点匹配不到下一层的 ---
            content = content.substring(m.end()).stripLeading();
            m.reset(content);
        }
        return content;
    }

    /** 统一的目录解析（防路径穿越：ID 含 ../ 等直接拒绝）：用户级 ID 按优先级跨根定位，
     *  工作区 ID 解码后定位 <工作区>/.agents/skills/<目录名>（目录名已在解码时拒绝穿越） */
    private Path skillDirOf(String skillId) {
        if (skillId == null || skillId.isBlank()
                || skillId.contains("/") || skillId.contains("\\") || skillId.contains("..")) {
            throw ApiException.badRequest("非法的技能 ID");
        }
        String[] ws = decodeWorkspaceSkillId(skillId);
        if (ws != null) {
            return Paths.get(ws[0], ".agents", "skills", ws[1]);
        }
        return support.dirOf(skillId);
    }

    private Path skillFileOf(String skillId) {
        return skillDirOf(skillId).resolve(SKILL_FILE);
    }

    private String readSafely(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取技能文件：" + e.getMessage(), e);
        }
    }

    private Long mtimeOf(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return null;
        }
    }

    /** 群聊成员并集（含主持人，按先出现去重排序）：工作区技能「谁能用」的候选成员集 */
    private List<AgentRef> memberRefs(List<Conversation> convs) {
        LinkedHashMap<String, String> byId = new LinkedHashMap<>();
        for (Conversation c : convs) {
            List<String> ids = new ArrayList<>();
            if (c.getHostAgentId() != null && !c.getHostAgentId().isBlank()) {
                ids.add(c.getHostAgentId());
            }
            for (ConversationMember m : members.findByConversationIdOrderByCreatedAtAsc(c.getId())) {
                if (m.getAgentId() != null && !m.getAgentId().isBlank()) {
                    ids.add(m.getAgentId());
                }
            }
            for (String id : ids) {
                byId.putIfAbsent(id, agents.findById(id)
                        .map(Agent::getName)
                        .filter(n -> n != null && !n.isBlank())
                        .orElse(id));
            }
        }
        return byId.entrySet().stream()
                .map(en -> new AgentRef(en.getKey(), en.getValue()))
                .toList();
    }

    /** 绑定指定工作区目录的会话（路径按绝对路径归一化后比较） */
    private List<Conversation> conversationsForWorkspace(String workspace) {
        if (workspace == null || workspace.isBlank()) return List.of();
        Path norm = Paths.get(workspace).toAbsolutePath().normalize();
        List<Conversation> out = new ArrayList<>();
        for (Conversation c : conversations.findByWorkspaceIsNotNull()) {
            if (c.getWorkspace() != null && !c.getWorkspace().isBlank()
                    && Paths.get(c.getWorkspace()).toAbsolutePath().normalize().equals(norm)) {
                out.add(c);
            }
        }
        return out;
    }

    /** scope.json 选中的成员（agents 数组）；缺省/未配置/坏 JSON 返回空清单（开关关闭时 = 无人可用） */
    private List<String> scopeAgentsOf(Path dir) {
        Path scope = dir.resolve(SCOPE_FILE);
        if (!Files.isRegularFile(scope)) return List.of();
        try {
            var allow = Json.mapper().readTree(Files.readString(scope, StandardCharsets.UTF_8)).path("agents");
            if (!allow.isArray() || allow.size() == 0) return List.of();
            List<String> out = new ArrayList<>();
            for (var n : allow) {
                out.add(n.asText());
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 技能 SKILL.md 实际路径（审批卡片展示用）：工作区 ID 解码到工作区目录，用户级按根优先级解析 */
    public Path skillFilePath(String skillId) {
        return skillFileOf(skillId);
    }
}
