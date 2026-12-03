package com.guyu.agentteam.dto;

import com.guyu.agentteam.common.Json;

import java.util.List;

/** content 与 attachments 至少一项非空；附件为绝对路径，类型由服务端判定；quote 为被引用消息快照（可空） */
public record SendRequest(String content, List<AttachmentInput> attachments, Json.Quote quote) {

    public record AttachmentInput(String path) {
    }
}
