package com.guyu.agentteam.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * 后台任务：智能体用 run_in_background 把命令放到会话后台运行，立即返回不占回合。
 * status: running=运行中 | succeeded/failed=自然退出（按退出码）| stopped=被主动终止 | interrupted=应用重启时仍在运行。
 * 唯一被唤醒的是自然退出（wake_status: none=未唤醒 | sent=已注入唤醒 | merged=并入下一轮上下文）；
 * stopped 无新信息不唤醒，interrupted 进程已随上次 JVM 消亡无从汇报。输出全文在 output_path 文件，库里只记字节数。
 */
@Getter
@Setter
@Entity
@Table(name = "background_tasks")
public class BackgroundTask {

    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_STOPPED = "stopped";
    public static final String STATUS_INTERRUPTED = "interrupted";

    public static final String WAKE_NONE = "none";
    public static final String WAKE_SENT = "sent";
    public static final String WAKE_MERGED = "merged";

    @Id
    private String id;
    private String conversationId;
    private String agentId;
    private String command;
    /** 模型附的一句意图（任务名/卡片展示用），可空 */
    private String description;
    private Long pid;
    private String status;
    private Integer exitCode;
    private Long startedAt;
    private Long endedAt;
    /** 输出日志文件绝对路径（data/bgtasks/{id}.log） */
    private String outputPath;
    private Long outputBytes;
    /** 输出超限停采或压缩时丢过中段 */
    private boolean outputTruncated;
    private String wakeStatus;
}
