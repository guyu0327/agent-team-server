package com.guyu.agentteam.dto;

import java.util.List;

/**
 * 更新时 apiKey 传 null 或空串表示保持不变；protocol 传 null 或空串按对话预设（openai-chat）处理；
 * reasoningEffort 传 null 或空串表示不发送该参数；
 * name 为预设显示名（供应商模式前端自动取供应商名、自定义模式取地址域名），可空，空则按地址域名推导；
 * models 为有序模型 ID 列表，必填至少一项；
 * defaultModel 为用户点选的默认模型，空或不在此列表时按列表第一个处理。
 */
public record ModelPresetUpsertRequest(String name, String protocol, String baseUrl, String apiKey, String remark,
                                       String reasoningEffort, List<String> models, String defaultModel) {
}
