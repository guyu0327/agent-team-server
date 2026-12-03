package com.guyu.agentteam.common;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/** 消息附件 JSON 与对象互转 */
public final class Json {

    public record Attachment(String path, String type, String name, boolean consumed) {

        /** 新建附件默认未阅（consumed=false）：图片在被模型看过一轮后由上下文压缩服务标记为已阅 */
        public Attachment(String path, String type, String name) {
            this(path, type, name, false);
        }
    }

    /** 消息引用快照：发送时前端解析好发送者显示名随消息提交，之后改名/删除不影响历史展示 */
    public record Quote(String senderType, String senderName, String content) {
    }

    private static final TypeReference<List<Attachment>> ATTACHMENT_LIST = new TypeReference<>() {
    };

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Json() {
    }

    /** 全项目共享的 Jackson 3 实例：所有 JSON 互转统一走它，避免多处自建实例行为漂移（Jackson 2 已全部迁出） */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static String writeAttachments(List<Attachment> attachments) {
        return MAPPER.writeValueAsString(attachments);
    }

    /** 解析附件 JSON；空值或格式非法返回空列表 */
    public static List<Attachment> readAttachments(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<Attachment> list = MAPPER.readValue(json, ATTACHMENT_LIST);
            return list == null ? List.of() : list;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static final TypeReference<List<Map<String, Object>>> MAP_LIST = new TypeReference<>() {
    };

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    /** 解析 JSON 对象；空值或格式非法返回 null（工具入参提取用） */
    public static Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, MAP);
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析联网活动 JSON（Message.webActivity）；空值或格式非法返回 null（前端据此不渲染折叠条） */
    public static List<Map<String, Object>> readWebActivity(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, MAP_LIST);
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析浏览记录 JSON（Message.browseActivity）；空值或格式非法返回 null（前端据此不渲染折叠条） */
    public static List<Map<String, Object>> readBrowseActivity(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, MAP_LIST);
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析通用工具调用 JSON（Message.toolActivity）；空值或格式非法返回 null（前端据此不渲染折叠条） */
    public static List<Map<String, Object>> readToolActivity(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, MAP_LIST);
        } catch (Exception e) {
            return null;
        }
    }

    public static String writeQuote(Quote quote) {
        return MAPPER.writeValueAsString(quote);
    }

    /** 解析引用快照 JSON（Message.quote）；空值或格式非法返回 null（无引用的消息不进注入与展示） */
    public static Quote readQuote(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            Quote q = MAPPER.readValue(json, Quote.class);
            return q == null || (q.content() == null || q.content().isBlank())
                    && (q.senderName() == null || q.senderName().isBlank()) ? null : q;
        } catch (Exception e) {
            return null;
        }
    }
}
