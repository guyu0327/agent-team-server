package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.dto.CoordinationLimitsDto;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * 回合时长限制（协作/单聊/群聊全部回复回合通用）：持久化于 app_settings（key=coordination.limits）。
 * ReAct 迭代不设上限，运行时长完全由这里的整体/单成员/空闲三个时间兜底；读取时对越界数据钳制，坏数据回落默认值。
 */
@Service
public class CoordinationLimitsService {

    public static final int DEFAULT_OVERALL_MINUTES = 60;
    public static final int DEFAULT_MEMBER_MINUTES = 5;
    public static final int DEFAULT_IDLE_MINUTES = 5;
    private static final int OVERALL_MAX = 1440;
    private static final int MEMBER_MAX = 120;
    private static final int IDLE_MAX = 60;
    private static final String KEY = "coordination.limits";

    private final SettingsStore store;
    private final ObjectMapper mapper = Json.mapper();

    public CoordinationLimitsService(SettingsStore store) {
        this.store = store;
    }

    public record Limits(int overallMinutes, int memberMinutes, int idleMinutes) {
    }

    public Limits load() {
        String json = store.read(KEY);
        if (json == null) {
            return new Limits(DEFAULT_OVERALL_MINUTES, DEFAULT_MEMBER_MINUTES, DEFAULT_IDLE_MINUTES);
        }
        try {
            // Jackson3 默认缺组件按 null 反序列化报错（FAIL_ON_NULL_FOR_PRIMITIVES）：旧快照无
            // idleMinutes 会整体失败回落全默认，须关掉该特性让缺省落 0，再按字段逐个回落/钳制
            Limits raw = mapper.readerFor(Limits.class)
                    .without(tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                    .readValue(json);
            // 旧快照无 idleMinutes（=0）：回落默认而不是钳到 1，避免存量配置突然变得激进
            return new Limits(
                    clamp(raw.overallMinutes(), DEFAULT_OVERALL_MINUTES, OVERALL_MAX),
                    clamp(raw.memberMinutes(), DEFAULT_MEMBER_MINUTES, MEMBER_MAX),
                    clamp(raw.idleMinutes() < 1 ? DEFAULT_IDLE_MINUTES : raw.idleMinutes(),
                            DEFAULT_IDLE_MINUTES, IDLE_MAX));
        } catch (Exception e) {
            return new Limits(DEFAULT_OVERALL_MINUTES, DEFAULT_MEMBER_MINUTES, DEFAULT_IDLE_MINUTES);
        }
    }

    public CoordinationLimitsDto save(int overallMinutes, int memberMinutes, int idleMinutes) {
        if (overallMinutes < 1 || overallMinutes > OVERALL_MAX) {
            throw new ApiException(400, "整体超时需在 1-" + OVERALL_MAX + " 分钟之间");
        }
        if (memberMinutes < 1 || memberMinutes > MEMBER_MAX) {
            throw new ApiException(400, "单成员超时需在 1-" + MEMBER_MAX + " 分钟之间");
        }
        if (idleMinutes < 1 || idleMinutes > IDLE_MAX) {
            throw new ApiException(400, "空闲超时需在 1-" + IDLE_MAX + " 分钟之间");
        }
        String json;
        try {
            json = mapper.writeValueAsString(new Limits(overallMinutes, memberMinutes, idleMinutes));
        } catch (Exception e) {
            throw new ApiException(500, "保存协作限制失败");
        }
        store.write(KEY, json);
        return new CoordinationLimitsDto(overallMinutes, memberMinutes, idleMinutes);
    }

    private int clamp(int v, int def, int max) {
        if (v < 1) return def;
        return Math.min(v, max);
    }
}
