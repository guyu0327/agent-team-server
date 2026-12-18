package com.guyu.agentteam.dto;

import java.util.List;

public record ConversationDto(String id, String type, String category, String name, String agentId,
                              List<String> memberIds, String chatMode, String hostAgentId, boolean pinned,
                              String lastMessage, Long lastMessageTime, long unreadCount,
                              Long archivedTime, String channel, String wechatPeer, String qqPeer,
                              String qqKind, boolean planConfirm, String forkedFrom, String forkLabel,
                              String forkSourceName, String modelName, String reasoningEffort,
                              String workspace) {
}
