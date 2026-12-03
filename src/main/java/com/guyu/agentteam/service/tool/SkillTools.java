package com.guyu.agentteam.service.tool;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.dto.SkillDetailDto;
import com.guyu.agentteam.dto.SkillSummaryDto;
import com.guyu.agentteam.dto.SkillUpsertRequest;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.OperationGrant;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.service.SkillService;
import com.guyu.agentteam.service.SkillSupport;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 技能工具：install_skill（受控审批 + 默认自动启用到发起智能体）+ update_skill（改名称/描述/正文/辅助文件，
 * 受控审批）+ delete_skill（整目录删除，受控审批、不可恢复）+ list_skills（已装技能列表，只读）。
 * 技能目录在文件沙箱外，智能体不能裸写 SKILL.md——增删改都走本工具，复用 SkillService 的
 * ID 规则/非空/重名/frontmatter 校验；启用直接追加 agent.skillIds，下一轮构建 ReActAgent 时生效。
 */
@Service
public class SkillTools {

    /** 与 SkillService 一致的目录名规则：先本地校验才能拼审批路径，防路径穿越 */
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-_]{0,63}$");
    /** 审批卡片 detail 里正文截断长度，防止超长技能把卡片撑爆 */
    private static final int DETAIL_BODY_MAX = 2000;

    private final SkillService skills;
    private final SkillSupport support;
    private final AgentRepository agents;

    public SkillTools(SkillService skills, SkillSupport support, AgentRepository agents) {
        this.skills = skills;
        this.support = support;
        this.agents = agents;
    }

    /** agent 为发起安装/查询的智能体（编排协作里是被委派成员），启用绑定写它的 skillIds */
    public void register(Toolkit toolkit, Agent agent, OpRequestSink sink) {
        toolkit.registerTool(new SkillTool(skills, support, agents, agent, sink));
    }

    public static class SkillTool {

        private final SkillService skills;
        private final SkillSupport support;
        private final AgentRepository agents;
        private final Agent self;
        private final OpRequestSink sink;

        SkillTool(SkillService skills, SkillSupport support, AgentRepository agents,
                  Agent self, OpRequestSink sink) {
            this.skills = skills;
            this.support = support;
            this.agents = agents;
            this.self = self;
            this.sink = sink;
        }

        @Tool(name = "list_skills", description = "List all installed skills: id, name, description, enable "
                + "count and whether you are among them (含你/不含你). Use it to find skill ids for "
                + "install/update/delete.")
        public String listSkills() {
            try {
                List<SkillSummaryDto> list = skills.list();
                if (list.isEmpty()) {
                    return "当前没有已安装的技能。";
                }
                // 同轮刚 install 过时 self 字段是旧的，启用状态以库里最新为准
                List<String> selfIds = SkillSupport.parseIds(
                        agents.findById(self.getId()).map(Agent::getSkillIds).orElse(null));
                StringBuilder sb = new StringBuilder("已安装技能（共 ").append(list.size()).append(" 个）：");
                for (SkillSummaryDto s : list) {
                    sb.append("\n- ").append(s.skillId())
                            .append(" · ").append(s.name())
                            .append(" — ").append(s.description());
                    if (s.shadowed()) {
                        sb.append("（同名技能已被更高优先级目录遮蔽，当前不生效）");
                    } else {
                        sb.append("（来源：").append(s.sourceLabel()).append("）");
                    }
                    if (s.global()) {
                        sb.append("（全局：所有智能体可用）");
                    } else if (s.agentCount() == 0) {
                        sb.append("（尚未启用到任何智能体）");
                    } else {
                        sb.append("（已启用：").append(s.agentCount()).append(" 个智能体")
                                .append(selfIds.contains(s.skillId()) ? "，含你）" : "，不含你）");
                    }
                    List<String> res = skills.listResources(s.skillId());
                    if (!res.isEmpty()) {
                        sb.append("\n  辅助文件：").append(prettyResourceList(res));
                    }
                }
                return sb.toString();
            } catch (Exception e) {
                return "读取技能列表失败：" + messageOf(e);
            }
        }

        @Tool(name = "update_skill", concurrencySafe = false, description = "Update an existing skill by id: "
                + "name, description and/or Markdown body; only provided fields change, effective next round. "
                + "For new skills use install_skill. User must approve via card.")
        public String updateSkill(
                @ToolParam(name = "skill_id", required = true,
                        description = "Id of the skill to update, from list_skills")
                String skillId,
                @ToolParam(name = "name", required = false,
                        description = "New display name; omit to keep current (must not duplicate another "
                                + "skill's name)")
                String name,
                @ToolParam(name = "description", required = false,
                        description = "New one-line description; omit to keep current")
                String description,
                @ToolParam(name = "content", required = false,
                        description = "New full Markdown body replacing the old one entirely; omit to keep "
                                + "current")
                String content,
                @ToolParam(name = "files", required = false,
                        description = "Optional auxiliary files to write/overwrite, as a JSON object mapping "
                                + "relative paths to text content. Existing files with the same paths are "
                                + "replaced; other files untouched. SKILL.md and scope.json are reserved.")
                String filesJson,
                @ToolParam(name = "reason", required = false,
                        description = "Reason for the approval card")
                String reason) {
            String id = skillId == null ? "" : skillId.trim();
            SkillDetailDto cur;
            try {
                cur = skills.get(id);
            } catch (Exception e) {
                return "修改失败：技能「" + id + "」不存在或读取失败（" + messageOf(e) + "）。"
                        + "可先用 list_skills 确认 skill_id。";
            }
            String nm = name == null ? "" : name.trim();
            String desc = description == null ? "" : description.replace("\n", " ").trim();
            String body = content; // null = 保持原正文
            boolean nameChanged = !nm.isEmpty() && !nm.equals(cur.name());
            boolean descChanged = !desc.isEmpty() && !desc.equals(cur.description());
            boolean bodyChanged = body != null && !body.equals(cur.content());
            if (!nameChanged && !descChanged && !bodyChanged && (filesJson == null || filesJson.isBlank())) {
                return "没有需要修改的内容：name/description/content 与现状一致，files 也未提供。";
            }
            Map<String, String> files = null;
            String filesErr = null;
            if (filesJson != null && !filesJson.isBlank()) {
                try {
                    files = Json.mapper().readValue(filesJson, new TypeReference<LinkedHashMap<String, String>>() { });
                    if (files != null && files.isEmpty()) {
                        files = null;
                    }
                    if (files != null) {
                        for (String key : files.keySet()) {
                            skills.validateResourcePath(key);
                        }
                    }
                } catch (Exception e) {
                    files = null;
                    filesErr = messageOf(e);
                }
            }
            if (filesErr != null) {
                return "修改失败：files 参数无效（需为 {\"相对路径\": \"文本内容\"} 形式的 JSON 对象）：" + filesErr;
            }
            StringBuilder detail = new StringBuilder("修改技能「").append(cur.name()).append("」（ID: ").append(id).append("）");
            if (nameChanged) {
                detail.append("\n名称：").append(cur.name()).append(" → ").append(nm);
            }
            if (descChanged) {
                detail.append("\n描述：").append(cur.description()).append(" → ").append(desc);
            }
            if (bodyChanged) {
                detail.append("\n正文将整体替换为：\n").append(truncateBody(body));
            }
            if (files != null) {
                detail.append("\n辅助文件写入/覆盖：").append(prettyResourceList(files.keySet()));
            }
            if (sink != null && !sink.request(OperationGrant.OP_SKILL_UPDATE,
                    support.canonicalDir().resolve(id).resolve("SKILL.md").toString(), detail.toString(), reason)) {
                return "用户未批准本次修改，技能未被更改。请尊重用户的决定，不要原样重复提交；"
                        + "调整方案后确有必要时可再次发起审批。";
            }
            try {
                skills.update(id, new SkillUpsertRequest(id,
                        nameChanged ? nm : cur.name(),
                        descChanged ? desc : cur.description(),
                        bodyChanged ? body : cur.content()));
            } catch (Exception e) {
                return "修改失败：" + messageOf(e);
            }
            String filesNote = "";
            if (files != null) {
                try {
                    skills.writeResources(id, files);
                } catch (Exception e) {
                    filesNote = "技能已修改，但辅助文件写入失败：" + messageOf(e) + "。";
                }
            }
            return "已修改技能「" + (nameChanged ? nm : cur.name()) + "」（ID: " + id + "）"
                    + (filesNote.isEmpty() ? "，从下一轮对话起按新内容加载。" : "。" + filesNote)
                    + "请转告用户：技能可在「技能」页查看。";
        }

        @Tool(name = "delete_skill", concurrencySafe = false, description = "Permanently delete an installed "
                + "skill by id (directory, auxiliary files and enable records). Irreversible; for content "
                + "fixes prefer update_skill. User must approve via card.")
        public String deleteSkill(
                @ToolParam(name = "skill_id", required = true,
                        description = "Id of the skill to delete, from list_skills")
                String skillId,
                @ToolParam(name = "reason", required = false,
                        description = "Reason for the approval card")
                String reason) {
            String id = skillId == null ? "" : skillId.trim();
            SkillDetailDto cur;
            try {
                cur = skills.get(id);
            } catch (Exception e) {
                return "删除失败：技能「" + id + "」不存在或读取失败（" + messageOf(e) + "）。"
                        + "可先用 list_skills 确认 skill_id。";
            }
            String detail = "删除技能「" + cur.name() + "」（ID: " + id + "）\n描述：" + cur.description()
                    + "\n该操作不可恢复，技能目录（含辅助文件）与各智能体的启用记录将被一并清除。";
            if (sink != null && !sink.request(OperationGrant.OP_SKILL_DELETE,
                    support.canonicalDir().resolve(id).resolve("SKILL.md").toString(), detail, reason)) {
                return "用户未批准本次删除，技能未被删除。请尊重用户的决定，不要重复提交同样的删除。";
            }
            try {
                skills.delete(id);
            } catch (Exception e) {
                return "删除失败：" + messageOf(e);
            }
            return "已删除技能「" + cur.name() + "」（ID: " + id + "）。请转告用户：删除即时生效。";
        }

        @Tool(name = "install_skill", concurrencySafe = false, description = "Install a new skill (Markdown "
                + "capability doc) into the skill library, enabled for yourself by default; effective from "
                + "the next round. skill_id and name must be unique; description is required — agents use "
                + "it to decide loading. User must approve via card.")
        public String installSkill(
                @ToolParam(name = "skill_id", required = true,
                        description = "Skill directory id: lowercase letters/digits/hyphen/underscore, "
                                + "e.g. 'anysearch'")
                String skillId,
                @ToolParam(name = "name", required = true,
                        description = "Skill display name (becomes the frontmatter name, the skill's identity; "
                                + "must not duplicate an installed skill's name)")
                String name,
                @ToolParam(name = "description", required = true,
                        description = "One-line description of what the skill is for and when to use it; "
                                + "must be non-empty")
                String description,
                @ToolParam(name = "content", required = false,
                        description = "Skill body in Markdown: steps, guidelines, examples. Optional but "
                                + "recommended")
                String content,
                @ToolParam(name = "enable", required = false,
                        description = "true (default) to also enable this skill for yourself after installing")
                Boolean enable,
                @ToolParam(name = "global", required = false,
                        description = "true to make the skill available to ALL agents (ask the user first); "
                                + "default false = only agents it is enabled for")
                Boolean global,
                @ToolParam(name = "files", required = false,
                        description = "Optional auxiliary files as JSON {\"relative/path\": \"content\"}; parent "
                                + "folders auto-created; SKILL.md and scope.json are reserved. Keep files small and few")
                String filesJson,
                @ToolParam(name = "reason", required = false,
                        description = "Reason for the approval card")
                String reason) {
            String id = skillId == null ? "" : skillId.trim();
            String nm = name == null ? "" : name.trim();
            String desc = description == null ? "" : description.replace("\n", " ").trim();
            String body = content == null ? "" : content;
            boolean enableIt = enable == null || enable;
            boolean globalIt = global != null && global;
            Map<String, String> files = null;
            String filesErr = null;
            if (filesJson != null && !filesJson.isBlank()) {
                try {
                    files = Json.mapper().readValue(filesJson, new TypeReference<LinkedHashMap<String, String>>() { });
                    if (files != null && files.isEmpty()) {
                        files = null;
                    }
                    if (files != null) {
                        for (String key : files.keySet()) {
                            skills.validateResourcePath(key);
                        }
                    }
                } catch (Exception e) {
                    files = null;
                    filesErr = messageOf(e);
                }
            }
            if (!ID_PATTERN.matcher(id).matches()) {
                return "安装失败：skill_id 只能包含小写字母、数字、连字符和下划线，且以字母或数字开头。";
            }
            // files 预检（JSON 形状 + 路径合法性）放在审批前：参数错误直接打回，不消耗一次用户审批
            if (filesErr != null) {
                return "安装失败：files 参数无效（需为 {\"相对路径\": \"文本内容\"} 形式的 JSON 对象）：" + filesErr;
            }
            // 重名预检放在审批前：避免用户批准了一个注定失败的安装
            try {
                for (SkillSummaryDto s : skills.list()) {
                    if (s.skillId().equals(id)) {
                        return "安装失败：技能 ID「" + id + "」已存在（名称：" + s.name()
                                + "）。如需更新其内容请改用 update_skill 工具，或换一个新 ID 安装。";
                    }
                    if (s.name().equals(nm)) {
                        return "安装失败：技能名称「" + nm + "」已被 ID「" + s.skillId() + "」使用，请换一个名称。";
                    }
                }
            } catch (Exception ignored) {
                // 预检读列表失败不阻断，交给 create 的正式校验兜底
            }
            Path target = support.canonicalDir().resolve(id).resolve("SKILL.md");
            String detail = "安装技能「" + nm + "」"
                    + (globalIt ? "（全局：所有智能体可用）" : enableIt ? "并启用到智能体「" + self.getName() + "」" : "（不启用）")
                    + "\nID：" + id + "\n描述：" + desc
                    + (files != null ? "\n辅助文件：" + prettyResourceList(files.keySet()) : "")
                    + "\n正文：\n" + truncateBody(body);
            if (sink != null && !sink.request(OperationGrant.OP_SKILL_INSTALL, target.toString(), detail, reason)) {
                return "用户未批准本次安装，技能未安装。请尊重用户的决定，不要重复提交同样的安装。";
            }
            try {
                skills.create(new SkillUpsertRequest(id, nm, desc, body));
                if (globalIt) {
                    skills.setGlobal(id, true);
                }
            } catch (Exception e) {
                return "安装失败：" + messageOf(e);
            }
            if (files != null) {
                try {
                    skills.writeResources(id, files);
                } catch (Exception e) {
                    return "技能「" + nm + "」已安装，但辅助文件写入失败：" + messageOf(e)
                            + "。SKILL.md 本体不受影响，可请用户在技能目录手动补齐后重试。";
                }
            }
            if (!enableIt) {
                return "已安装技能「" + nm + "」（ID: " + id + "），尚未启用；用户可在「智能体编辑」里勾选启用。";
            }
            try {
                enableForSelf(id);
                return "已安装技能「" + nm + "」（ID: " + id + "）并启用到你（" + self.getName() + "），"
                        + "从下一轮对话起可按需加载使用。请转告用户：技能可在「技能」页查看。";
            } catch (Exception e) {
                return "技能「" + nm + "」已安装，但启用失败：" + messageOf(e)
                        + "。用户可在「智能体编辑」里手动勾选启用。";
            }
        }

        private void enableForSelf(String skillId) {
            Agent fresh = agents.findById(self.getId())
                    .orElseThrow(() -> new IllegalStateException("智能体不存在"));
            List<String> ids = new ArrayList<>();
            if (fresh.getSkillIds() != null && !fresh.getSkillIds().isBlank()) {
                Arrays.stream(fresh.getSkillIds().split(","))
                        .map(String::trim).filter(s -> !s.isEmpty()).forEach(ids::add);
            }
            if (!ids.contains(skillId)) {
                ids.add(skillId);
            }
            fresh.setSkillIds(String.join(",", ids));
            agents.save(fresh);
        }

        private String truncateBody(String body) {
            String flat = body.replace("\r\n", "\n").strip();
            return flat.length() <= DETAIL_BODY_MAX ? flat
                    : flat.substring(0, DETAIL_BODY_MAX) + "\n…[正文过长已截断]";
        }

        /** 资源清单展示：排序后最多列 6 个，超出折叠为「等 N 个」 */
        private String prettyResourceList(Collection<String> paths) {
            List<String> sorted = new ArrayList<>(paths);
            Collections.sort(sorted);
            int max = 6;
            String joined = String.join("、", sorted.subList(0, Math.min(max, sorted.size())));
            return sorted.size() <= max ? joined : joined + " 等 " + sorted.size() + " 个";
        }

        private String messageOf(Exception e) {
            String msg = e.getMessage();
            return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
        }
    }
}
