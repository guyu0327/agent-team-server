package com.guyu.agentteam.dto;

/**
 * 系统内置智能体卡片：角色定义（固定）+ 当前 pin 的模型（可变），通讯录「系统内置」分组与详情页共用。
 * defaultReviewEnabled 仅工具审批器携带：新会话默认开启智能审批的全局开关；其余角色为 null。
 */
public record BuiltinAgentDto(String roleId, String name, String nameEn, String description, String descriptionEn,
                              String prompt, String avatar, double temperature,
                              String pinnedPresetId, String presetName, Boolean defaultReviewEnabled) {
}
