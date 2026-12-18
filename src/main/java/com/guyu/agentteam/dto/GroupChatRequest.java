package com.guyu.agentteam.dto;

import java.util.List;

/** workspace：可选的会话工作区目录（仅群聊），建群即指定；未传/空白按全局主工作区处理 */
public record GroupChatRequest(String name, List<String> memberIds, String chatMode, String hostAgentId,
                               String workspace) {
}
