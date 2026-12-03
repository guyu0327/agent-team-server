package com.guyu.agentteam.dto;

import java.util.List;

/**
 * 更新文件沙箱设置：root 可为相对路径，extraDirs 必须是绝对路径；
 * migrate=true 且主目录变更时把旧工作区内容整体迁入新目录
 */
public record WorkspaceSettingsRequest(String root, List<String> extraDirs, boolean migrate) {
}
