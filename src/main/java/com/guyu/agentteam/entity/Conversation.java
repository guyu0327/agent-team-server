package com.guyu.agentteam.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "conversations")
public class Conversation {

    @Id
    private String id;
    private String userId;
    private String type;
    /** 会话类别：chat=普通聊天（消息页）| task=定时任务线程/群（任务页） */
    private String category;
    private String name;
    /** 来源通道：wechat=iLink 微信会话（桌面端只读），null=应用内会话 */
    private String channel;
    /** 微信好友短标识（shortId，后 8 位）：会话按好友建，列表里显示为「微信」 */
    private String wechatPeer;
    /** QQ 对端短标识：私聊=用户 openid 尾 8 位，群聊=群 openid 尾 8 位，列表里以「QQ · 尾8」区分 */
    private String qqPeer;
    /** QQ 会话类型：c2c=私聊 | group=群聊（决定列表名前缀「QQ」/「QQ群」） */
    private String qqKind;
    /** 聊天模式：passive（默认）| free，仅群聊有意义 */
    private String chatMode;
    /** 任务计划确认：开启（默认）时编排协作 create_team/delegate 前必须先提交计划经用户批准。
     * 字段初始化为 true——新建会话的 INSERT 会显式带上全部列，列级 DEFAULT 兜不住 JPA 的显式 NULL */
    private Boolean planConfirm = true;
    /** 智能审批：开启时未经会话授权落库的受控操作申请先由审批官（独立审批模型，非智能体）裁决，
     * 合理放行、不合理拒绝、拿不准才弹卡交用户；字段初始化为 false（默认关，同上 JPA 显式列缘由） */
    private Boolean reviewEnabled = false;
    /** 群聊编排者（会话角色，不再绑定智能体全局身份）：被动模式由他协调，谁拉群谁默认是编排者；空=未设置，全员依次回复 */
    private String hostAgentId;
    private boolean pinned;
    private String lastMessage;
    private Long lastMessageAt;
    private Long lastReadAt;
    private Long createdAt;
    private Long updatedAt;
    /** 历史会话归档时间：非空表示已归档（重置/解散/删除后进入历史），活跃查询一律排除 */
    private Long archivedAt;
    /** 会话分叉来源：非空表示本会话是从该会话复制出的分支（列表打「分叉」标签、可跳回原会话） */
    private String forkedFrom;
    /** 分叉层级标号：根分支 1、2、3…；分叉的分叉延续父层级 1-1、1-1-1…（列表徽标与名称后缀用） */
    private String forkLabel;
    /** 会话标题已由用户定名（改名/手动生成）：true 后自动命名不再覆盖 */
    private Boolean titleCustom = false;
    /** 早期历史的滚动摘要（上下文压缩产物），非空时拼进智能体 system prompt */
    private String contextDigest;
    /** 摘要水位线：记录已被摘要覆盖的最后一条消息 id，其之前的消息不再注入上下文 */
    private String digestWatermark;
    /** 定时任务归档快照：删除任务归档消息时保存的任务配置 JSON，供历史页「恢复任务」重建 */
    private String taskSnapshot;
    /** 上下文指示实测锚点：会话最近一次模型调用的真实注入 token 数（provider usage.prompt_tokens）。
     * 非空时指示条与压缩触发线取 max(估算, 实测)——provider 数出来的不会少算；压缩成功后清空重测 */
    private Long lastContextTokens;
    /** 会话级模型切换（单聊）：用户在消息页点选的预设内模型 ID；NULL/空白或已不在预设列表时按预设默认模型处理。
     * 只作用于本会话主智能体的回复模型，不随智能体带走；回复进行中不可切换（回合末整行保存会回写回合初快照） */
    private String modelName;
    /** 会话级推理强度（单聊）：消息页切换弹窗点选的档位（low/medium/high）；NULL/空白按预设档位处理，
     * 后端按协议换算思考参数。作用域与 modelName 相同：仅本会话主回复模型，回复进行中不可切换 */
    private String reasoningEffort;
    /** 会话工作区（群聊）：该群聊专属的工作区目录绝对路径；NULL/空白按全局主工作区处理。
     * 文件工具相对路径基准与沙箱首根随之切换（全局主工作区与白名单仍可按绝对路径访问）；
     * 目录由用户在界面显式选择、应用代为创建，切换时未手动改名的群自动跟随目录名 */
    private String workspace;
}
