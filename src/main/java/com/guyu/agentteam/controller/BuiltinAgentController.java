package com.guyu.agentteam.controller;

import com.guyu.agentteam.dto.BuiltinAgentDto;
import com.guyu.agentteam.service.BuiltinAgentService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 系统内置智能体：只开放模型指定（其余字段代码内固定，不可改） */
@RestController
@RequestMapping("/api/builtin-agents")
public class BuiltinAgentController {

    private final BuiltinAgentService builtinAgents;

    public BuiltinAgentController(BuiltinAgentService builtinAgents) {
        this.builtinAgents = builtinAgents;
    }

    @GetMapping
    public List<BuiltinAgentDto> list() {
        return builtinAgents.list();
    }

    /** 指定/清除某角色的模型：presetId 空串或 null 即清除（回落自动选择逻辑） */
    @PutMapping("/{roleId}/preset")
    public Map<String, Object> setPreset(@PathVariable String roleId,
                                         @RequestBody Map<String, String> body) {
        builtinAgents.setPreset(roleId, body == null ? null : body.get("presetId"));
        return Map.of("ok", true);
    }

    /** 新会话默认开启智能审批的全局开关（仅工具审批器持有） */
    @PutMapping("/{roleId}/default-review")
    public Map<String, Object> setDefaultReview(@PathVariable String roleId,
                                                @RequestBody Map<String, Object> body) {
        if (!"review_officer".equals(roleId)) {
            throw com.guyu.agentteam.common.ApiException.badRequest("该开关仅工具审批器提供");
        }
        Object enabled = body == null ? null : body.get("enabled");
        if (!(enabled instanceof Boolean b)) {
            throw com.guyu.agentteam.common.ApiException.badRequest("enabled 必须为布尔值");
        }
        builtinAgents.setDefaultReviewEnabled(b);
        return Map.of("ok", true, "enabled", b);
    }
}
