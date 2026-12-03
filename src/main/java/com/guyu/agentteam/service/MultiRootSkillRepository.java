package com.guyu.agentteam.service;

import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.AgentSkillRepositoryInfo;
import io.agentscope.core.skill.repository.FileSystemSkillRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多根技能仓库：把 ~/.agents/skills（正本）与 ~/.claude/skills、~/.cursor/skills、~/.gemini/skills
 * 等厂商扫描根合成一个仓库。frontmatter 的 name 是技能身份——同名技能按根优先级遮蔽（正本最高），
 * getSkill/getAllSkills 只暴露生效技能；save/delete 按 name 委派给持有该技能的子仓库。
 * 构建时急加载全部技能（技能目录都很小），每轮新建实例，天然感知外部文件改动。
 */
public class MultiRootSkillRepository implements AgentSkillRepository {

    private final List<AgentSkillRepository> children;
    /** frontmatter name → 生效技能（按根优先级去重后） */
    private final Map<String, AgentSkill> byName = new LinkedHashMap<>();
    /** frontmatter name → 持有该技能的子仓库（save/delete 委派用） */
    private final Map<String, AgentSkillRepository> owner = new HashMap<>();

    public MultiRootSkillRepository(List<AgentSkillRepository> children) {
        this.children = children;
        for (AgentSkillRepository child : children) {
            for (AgentSkill skill : child.getAllSkills()) {
                String name = skill.getName();
                if (name == null || name.isBlank() || byName.containsKey(name)) continue;
                byName.put(name, skill);
                owner.put(name, child);
            }
        }
    }

    @Override
    public AgentSkill getSkill(String name) {
        return byName.get(name);
    }

    @Override
    public List<String> getAllSkillNames() {
        return new ArrayList<>(byName.keySet());
    }

    @Override
    public List<AgentSkill> getAllSkills() {
        return new ArrayList<>(byName.values());
    }

    @Override
    public boolean skillExists(String name) {
        return byName.containsKey(name);
    }

    @Override
    public boolean save(List<AgentSkill> skills, boolean overwrite) {
        boolean ok = true;
        for (AgentSkill skill : skills) {
            AgentSkillRepository child = owner.get(skill.getName());
            if (child == null || !child.save(List.of(skill), overwrite)) {
                ok = false;
            }
        }
        return ok;
    }

    @Override
    public boolean delete(String name) {
        AgentSkillRepository child = owner.get(name);
        return child != null && child.delete(name);
    }

    @Override
    public AgentSkillRepositoryInfo getRepositoryInfo() {
        return children.isEmpty() ? null : children.get(0).getRepositoryInfo();
    }

    @Override
    public String getSource() {
        return children.isEmpty() ? "multi" : children.get(0).getSource();
    }

    @Override
    public void setWriteable(boolean writeable) {
        children.forEach(child -> child.setWriteable(writeable));
    }

    @Override
    public boolean isWriteable() {
        return children.stream().allMatch(AgentSkillRepository::isWriteable);
    }

    @Override
    public void close() {
        for (AgentSkillRepository child : children) {
            try {
                child.close();
            } catch (Exception ignored) {
            }
        }
    }
}
