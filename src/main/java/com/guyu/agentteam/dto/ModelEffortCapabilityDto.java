package com.guyu.agentteam.dto;

import java.util.List;

/**
 * 模型推理能力查询结果（会话切换器灰显与悬浮提示用）：
 * recognized=模型是否可识别；reasoning=是否推理模型；levels=原生支持的统一档位子集。
 */
public record ModelEffortCapabilityDto(boolean recognized, boolean reasoning, List<String> levels) {
}
