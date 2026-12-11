package com.guyu.agentteam.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** 会话级操作授权：审批卡片「本会话此类操作允许」的落库记录，行存在即该会话该类操作免询问 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "operation_grants")
@IdClass(OperationGrantId.class)
public class OperationGrant {

    public static final String OP_WRITE = "write";
    public static final String OP_EDIT = "edit";
    public static final String OP_SHELL = "shell";
    /** browser_open 的会话级授权：允许后该会话打开任意网页不再询问（后续点击/输入等跟进操作本就不再弹卡） */
    public static final String OP_BROWSER = "browser";
    public static final String OP_COMPUTER = "computer";
    /** 技能库变更按动作细分：安装 / 修改 / 删除各自独立授权（删除不可恢复，粒度单独控制） */
    public static final String OP_SKILL_INSTALL = "skill_install";
    public static final String OP_SKILL_UPDATE = "skill_update";
    public static final String OP_SKILL_DELETE = "skill_delete";
    /** 定时任务变更按动作细分：创建 / 修改 / 取消各自独立授权（创建自带后台放行策略，粒度单独控制） */
    public static final String OP_TASK_CREATE = "task_create";
    public static final String OP_TASK_UPDATE = "task_update";
    public static final String OP_TASK_DELETE = "task_delete";
    /** 删除文件/空目录（delete_file）：不可恢复，独立于写入授权单独弹卡 */
    public static final String OP_FILE_DELETE = "file_delete";
    /** MCP 服务器自助管理按动作细分：接入 / 修改 / 删除各自独立授权（低频档一次一确认）。
     * 注意命名以 mcp_ 开头但不是动态服务器授权 mcp_<serverId>——isKnownMcpOp 按 serverId 存在性校验，
     * 固定名 server_create 等永远查不到服务器，不会误判 */
    public static final String OP_MCP_SERVER_CREATE = "mcp_server_create";
    public static final String OP_MCP_SERVER_UPDATE = "mcp_server_update";
    public static final String OP_MCP_SERVER_DELETE = "mcp_server_delete";

    /**
     * opType 中文统称（运行日志与审批官输入共用一张表，避免两处映射口径分叉）。
     * 动态 MCP 工具类型经 mcpName 解析服务器名（「MCP·服务器名」）；mcpName 返回 null 或
     * 解析失败归为「MCP 工具（外部服务器）」。未知类型原样返回。
     */
    public static String typeName(String opType, java.util.function.UnaryOperator<String> mcpName) {
        if (opType == null) {
            return "未知操作";
        }
        return switch (opType) {
            case OP_WRITE -> "写入文件";
            case OP_EDIT -> "修改文件";
            case OP_SHELL -> "执行终端命令";
            case OP_BROWSER -> "打开网页";
            case OP_COMPUTER -> "键鼠操控";
            case OP_SKILL_INSTALL -> "安装技能";
            case OP_SKILL_UPDATE -> "修改技能";
            case OP_SKILL_DELETE -> "删除技能";
            case OP_TASK_CREATE -> "创建定时任务";
            case OP_TASK_UPDATE -> "修改定时任务";
            case OP_TASK_DELETE -> "取消定时任务";
            case OP_FILE_DELETE -> "删除文件";
            case OP_MCP_SERVER_CREATE -> "接入 MCP 服务器";
            case OP_MCP_SERVER_UPDATE -> "修改 MCP 服务器";
            case OP_MCP_SERVER_DELETE -> "删除 MCP 服务器";
            default -> {
                if (opType.startsWith("mcp_")) {
                    String id = opType.substring(4);
                    String n = mcpName != null ? mcpName.apply(id) : null;
                    yield n != null && !n.isBlank() ? "MCP·" + n : "MCP 工具（外部服务器）";
                }
                yield opType;
            }
        };
    }

    public static final String DECISION_ONCE = "once";
    public static final String DECISION_CONVERSATION = "conversation";
    public static final String DECISION_DENY = "deny";
    /** 浏览器专用：把目标域名加入全局白名单并放行本次请求，白名单域名此后不再询问 */
    public static final String DECISION_WHITELIST = "whitelist";

    @Id
    private String conversationId;
    @Id
    private String opType;
    private Long grantedAt;
}
