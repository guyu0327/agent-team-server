package com.guyu.agentteam.dto;

/**
 * 拉取供应商模型列表请求（表单当前值，可未保存）。
 * apiKey 留空且 presetId 非空时取库内已存密钥（编辑态「保持不变」场景）；
 * modelsUrl 为显式模型列表接口地址（内置供应商由前端提供），空则按协议从 baseUrl 推导。
 */
public record ModelListRequest(String protocol, String baseUrl, String apiKey, String presetId, String modelsUrl) {
}
