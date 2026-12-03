package com.guyu.agentteam.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** 回合统计：一轮回复（用户触发→done）的耗时/工具调用/被拒审批汇总，随 done 实时下发、按轮落库 */
@Getter
@Setter
@Entity
@Table(name = "round_stats")
public class RoundStats {

    /** 结束原因：done 正常收尾 / stopped 用户终止 / error 异常 */
    public static final String END_DONE = "done";
    public static final String END_STOPPED = "stopped";
    public static final String END_ERROR = "error";

    @Id
    private String id;
    private String conversationId;
    /** 本轮最后落库的消息：历史详情据此把统计挂到对应轮次末尾 */
    private String lastMessageId;
    private Long startAt;
    private Long durationMs;
    private Long toolCalls;
    private Long deniedOps;
    /** 参与回复的智能体名，逗号分隔（多应答者群聊） */
    private String responders;
    private String endReason;
    /** 触发来源：user 用户消息 / task 定时任务触发 / channel 微信QQ等通道 */
    private String trigger;
    private Long createdAt;
}
