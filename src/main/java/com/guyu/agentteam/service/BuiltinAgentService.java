package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.dto.BuiltinAgentDto;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.repository.ModelPresetRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 系统内置智能体的模型指定：设置内一张 {roleId → presetId} 映射（键 builtin.agents），
 * 未 pin 的角色返回空，各消费点走现有「借会话模型」逻辑。
 * 解析时双重校验：预设存在 + 对话协议（防预设后来被改成生图协议）；
 * 预设被删时 ModelPresetService.delete 调 clearPresetRefs 清映射，配合懒回退双保险。
 */
@Service
public class BuiltinAgentService {

    private static final String KEY = "builtin.agents";
    /** 新会话默认开启智能审批的全局开关（仅工具审批器卡片提供；只影响新会话，已有会话各自保留） */
    private static final String DEFAULT_REVIEW_KEY = "builtin.review.defaultOn";

    private final SettingsStore settings;
    private final ModelPresetRepository presets;

    public BuiltinAgentService(SettingsStore settings, ModelPresetRepository presets) {
        this.settings = settings;
        this.presets = presets;
    }

    /** 通讯录「系统内置」分组展示：角色定义 + 各自当前 pin 的预设 */
    public List<BuiltinAgentDto> list() {
        List<BuiltinAgentDto> result = new ArrayList<>();
        for (BuiltinAgentCatalog.Role role : BuiltinAgentCatalog.all()) {
            String pinnedId = pins().get(role.roleId());
            ModelPreset pinned = pinnedId == null ? null : presets.findById(pinnedId).orElse(null);
            String prompt = BuiltinAgentCatalog.DISCUSSION_MODERATOR.equals(role.roleId())
                    ? role.prompt() + "\n（可选成员名单在每次调用时按当前群成员动态注入）"
                    : role.prompt();
            Boolean defaultReview = BuiltinAgentCatalog.REVIEW_OFFICER.equals(role.roleId())
                    ? isDefaultReviewEnabled() : null;
            result.add(new BuiltinAgentDto(role.roleId(), role.name(), role.nameEn(),
                    role.description(), role.descriptionEn(), prompt,
                    BuiltinAgentCatalog.AVATAR, role.temperature(),
                    pinnedId == null || pinned == null ? "" : pinnedId,
                    pinned == null ? "" : pinned.getName(), defaultReview));
        }
        return result;
    }

    /** 用户指定/清除某内置角色的模型；presetId 空即清除。校验存在 + 对话协议 */
    public void setPreset(String roleId, String presetId) {
        BuiltinAgentCatalog.Role role = BuiltinAgentCatalog.of(roleId);
        if (role == null) {
            throw ApiException.notFound("内置智能体不存在");
        }
        Map<String, String> pins = new java.util.LinkedHashMap<>(pins());
        if (presetId == null || presetId.isBlank()) {
            pins.remove(roleId);
        } else {
            ModelPreset preset = presets.findById(presetId)
                    .orElseThrow(() -> ApiException.badRequest("模型不存在"));
            if (!ModelPresetService.isChatProtocol(preset.getProtocol())) {
                throw ApiException.badRequest("内置智能体只能指定对话模型，不能选择生图模型");
            }
            pins.put(roleId, presetId);
        }
        settings.write(KEY, serialize(pins));
    }

    /**
     * 某内置角色当前 pin 的模型；未 pin / 预设被删 / 协议不符返回空——调用方走现有借模型逻辑。
     * 懒回退：删预设清理失效时（如历史遗留），此处照样安全回落。
     */
    public Optional<ModelPreset> pinnedPreset(String roleId) {
        if (!BuiltinAgentCatalog.isRole(roleId)) {
            return Optional.empty();
        }
        String pinnedId = pins().get(roleId);
        if (pinnedId == null || pinnedId.isBlank()) {
            return Optional.empty();
        }
        return presets.findById(pinnedId)
                .filter(p -> ModelPresetService.isChatProtocol(p.getProtocol()));
    }

    /** 预设删除时清掉引用它的 pin（懒回退兜底之上保持设置整洁） */
    public void clearPresetRefs(String presetId) {
        Map<String, String> pins = pins();
        if (pins.isEmpty() || !pins.containsValue(presetId)) {
            return;
        }
        pins.values().removeIf(presetId::equals);
        settings.write(KEY, serialize(pins));
    }

    /** 新会话默认是否开启智能审批（全局，只影响之后新建的会话） */
    public boolean isDefaultReviewEnabled() {
        return "true".equalsIgnoreCase(settings.read(DEFAULT_REVIEW_KEY));
    }

    public void setDefaultReviewEnabled(boolean enabled) {
        settings.write(DEFAULT_REVIEW_KEY, String.valueOf(enabled));
    }

    private static String serialize(Map<String, String> pins) {
        try {
            return Json.mapper().writeValueAsString(pins);
        } catch (Exception e) {
            return "";
        }
    }

    private Map<String, String> pins() {
        String raw = settings.read(KEY);
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = Json.readMap(raw);
            Map<String, String> result = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Object> e : parsed.entrySet()) {
                if (BuiltinAgentCatalog.isRole(e.getKey()) && e.getValue() != null) {
                    String v = String.valueOf(e.getValue());
                    if (!v.isBlank()) {
                        result.put(e.getKey(), v);
                    }
                }
            }
            return result;
        } catch (Exception e) {
            return Map.of();
        }
    }
}
