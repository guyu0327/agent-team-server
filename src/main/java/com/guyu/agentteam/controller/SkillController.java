package com.guyu.agentteam.controller;

import com.guyu.agentteam.dto.ProjectSkillGroupDto;
import com.guyu.agentteam.dto.SkillDetailDto;
import com.guyu.agentteam.dto.SkillSummaryDto;
import com.guyu.agentteam.dto.SkillUpsertRequest;
import com.guyu.agentteam.service.SkillService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/skills")
public class SkillController {

    private final SkillService skills;

    public SkillController(SkillService skills) {
        this.skills = skills;
    }

    @GetMapping
    public List<SkillSummaryDto> list() {
        return skills.list();
    }

    /** 项目技能分组：每个绑定会话工作区的目录一组（工作区 → 群名），技能项带工作区编码 ID */
    @GetMapping("/projects")
    public List<ProjectSkillGroupDto> projects() {
        return skills.listProjects();
    }

    @GetMapping("/{skillId}")
    public SkillDetailDto get(@PathVariable String skillId) {
        return skills.get(skillId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public SkillDetailDto create(@RequestBody SkillUpsertRequest req) {
        return skills.create(req);
    }

    @PutMapping("/{skillId}")
    public SkillDetailDto update(@PathVariable String skillId, @RequestBody SkillUpsertRequest req) {
        return skills.update(skillId, req);
    }

    /** 使用范围：用户级技能设为/取消全局；工作区技能转译为「启用状态」+「可用成员」白名单 */
    @PutMapping("/{skillId}/scope")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setScope(@PathVariable String skillId, @RequestBody ScopeRequest req) {
        skills.setScope(skillId, req != null && req.global(), req == null ? null : req.agents());
    }

    /** 工作区技能 scope 请求体：agents 为成员白名单（null/空 = 全体成员可用） */
    public record ScopeRequest(boolean global, List<String> agents) {
    }

    /** 从全局技能库把选中技能复制进指定项目工作区（项目技能分组的安装入口），返回已装技能目录名 */
    @PostMapping("/workspace-install")
    public List<String> installToWorkspace(@RequestBody WorkspaceInstallRequest req) {
        return skills.installFromLibrary(req == null ? null : req.workspace(),
                req == null ? null : req.skillIds());
    }

    public record WorkspaceInstallRequest(String workspace, List<String> skillIds) {
    }

    @DeleteMapping("/{skillId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String skillId) {
        skills.delete(skillId);
    }
}
