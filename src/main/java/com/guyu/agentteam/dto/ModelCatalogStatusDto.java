package com.guyu.agentteam.dto;

/**
 * 模型能力目录状态（设置页展示）：
 * count=条目数；generated=快照生成日期；overrideActive=true 表示来自运行时自动刷新（用户目录快照）。
 */
public record ModelCatalogStatusDto(int count, String generated, boolean overrideActive) {
}
