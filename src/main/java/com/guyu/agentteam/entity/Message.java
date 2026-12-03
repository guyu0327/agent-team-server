package com.guyu.agentteam.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "messages")
public class Message {

    @Id
    private String id;
    private String conversationId;
    private String senderType;
    private String senderId;
    /** 外部通道发送者昵称（QQ 为平台随事件下发的 author.username），本地消息为 null */
    private String senderName;
    /** 外部通道发送者群角色（QQ 为 author.member_role：owner/admin，普通成员为空），本地消息为 null */
    private String senderRole;
    private String content;
    /** 附件 JSON：[{"path":"D:\\a\\b.py","type":"file","name":"b.py"}]，无附件为 null */
    private String attachments;
    private String type;
    /** 定时任务回合标注：本条消息由哪个定时任务触发产生（合成用户消息与该轮回复共用） */
    private String taskId;
    private String taskName;
    /** 联网活动 JSON：[{"tool":"web_search","query":"…","sites":[…]},{"tool":"fetch_webpage","url":"…","title":"…"}]，无活动为 null */
    private String webActivity;
    /** 浏览记录 JSON：[{"tool":"browser_open","url":"…","title":"…","ok":true,"screenshot":"…"}]，无浏览为 null */
    private String browseActivity;
    /** 通用工具调用 JSON：[{"tool":"read_file","ok":true}]（浏览器/联网工具自带展示，不重复记录），无为 null */
    private String toolActivity;
    /** 思考过程全文（推理模型）：仅回看展示，不进对话上下文；超长截断，无思考为 null */
    private String thinking;
    /** 引用快照 JSON：{"senderType":"user|agent","senderName":"…","content":"原文全文"}，发送时前端解析好显示名，无引用为 null */
    private String quote;
    private Long createdAt;
}
