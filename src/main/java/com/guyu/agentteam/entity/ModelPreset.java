package com.guyu.agentteam.entity;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.config.DpapiStringConverter;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@Entity
@Table(name = "model_presets")
public class ModelPreset {

    @Id
    private String id;
    /** 预设显示名（供应商模式取供应商名、自定义模式取地址域名），不参与模型调用 */
    private String name;
    /** 协议类型：openai-chat / anthropic-chat / gemini-chat（对话）/ dashscope-image、openai-image、siliconflow-image（文生图） */
    private String protocol;
    private String baseUrl;
    @Convert(converter = DpapiStringConverter.class)
    private String apiKey;
    /** 有序模型 ID 列表（JSON 数组存 TEXT）；默认模型由用户点选，不再按位置约定 */
    private String models;
    /** 默认调用模型（用户点选指定）；NULL/空白或不在此列表时回落列表第一个（旧数据兜底） */
    private String defaultModel;
    private String remark;
    /** 推理强度（reasoning_effort）：空串不发送该参数；部分供应商默认不返回思考内容，需显式 low/medium/high 开启 */
    private String reasoningEffort;
    private Long createdAt;
    private Long updatedAt;

    /** 解析模型列表；未存或损坏时回落 [name]（旧数据/异常兜底） */
    public List<String> modelList() {
        List<String> list = new ArrayList<>();
        if (models != null && !models.isBlank()) {
            try {
                for (JsonNode n : Json.mapper().readTree(models)) {
                    if (n.isTextual() && !n.asText().isBlank()) {
                        list.add(n.asText());
                    }
                }
            } catch (Exception ignore) {
                // JSON 损坏按未存处理，走 name 兜底
            }
        }
        if (list.isEmpty()) {
            String legacy = name == null ? "" : name.trim();
            if (!legacy.isEmpty()) {
                list.add(legacy);
            }
        }
        return list;
    }

    /** 实际生效的默认调用模型：显式指定且在列表内则用之；否则回落列表第一个，再回落 name（旧数据兜底） */
    public String resolveDefaultModel() {
        String picked = defaultModel == null ? "" : defaultModel.trim();
        if (!picked.isEmpty()) {
            List<String> list = modelList();
            if (list.contains(picked)) {
                return picked;
            }
        }
        List<String> list = modelList();
        return list.isEmpty() ? (name == null ? "" : name) : list.get(0);
    }

    public void setModelList(List<String> list) {
        if (list == null || list.isEmpty()) {
            this.models = "";
            return;
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(list.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        sb.append(']');
        this.models = sb.toString();
    }
}
