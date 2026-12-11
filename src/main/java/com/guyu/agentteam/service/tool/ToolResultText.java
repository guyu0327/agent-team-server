package com.guyu.agentteam.service.tool;

/**
 * 工具失败结果的统一文案：原因 + 建议。
 * 目标是让模型读到失败后拿到「下一步怎么办」的明确指引，减少对着报错原样盲试。
 * 模型侧结果可以带全细节；运行日志保持各工具现状不变。
 */
public final class ToolResultText {

    private ToolResultText() {
    }

    /** 拼装统一失败文案：【操作失败】原因，后跟编号建议（多条用「；」连接，整段以「。」收尾） */
    public static String fail(String reason, String... suggestions) {
        StringBuilder sb = new StringBuilder("【操作失败】").append(reason);
        if (suggestions.length > 0) {
            sb.append("\n建议：");
            for (int i = 0; i < suggestions.length; i++) {
                if (i > 0) {
                    sb.append("；");
                }
                sb.append(suggestions[i]);
            }
            sb.append("。");
        }
        return sb.toString();
    }

    /** shell 结果若以非 0 退出码收尾，追加自纠建议；正常输出与无退出码标记的结果原样返回 */
    public static String withExitAdvice(String output) {
        Integer code = exitCodeOf(output);
        return code != null && code != 0
                ? output + "\n建议：退出码非 0 表示命令执行失败。先阅读上方错误输出定位原因，"
                        + "修正命令后再重试，不要原样重复执行。"
                : output;
    }

    /** 提取结果末尾的退出码（Exit code: N）；无退出码标记返回 null */
    public static Integer exitCodeOf(String output) {
        if (output == null) {
            return null;
        }
        int idx = output.lastIndexOf("Exit code: ");
        if (idx < 0) {
            return null;
        }
        int start = idx + "Exit code: ".length();
        int end = start;
        while (end < output.length() && Character.isDigit(output.charAt(end))) {
            end++;
        }
        return end > start ? Integer.valueOf(output.substring(start, end)) : null;
    }

    /** 落日志用的全文截断：超长尾部标注截断（报错分层：模型侧有建议，日志留全量线索） */
    public static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) + "…（已截断）" : s;
    }

    /** 通用省略截断（null→空串，超长补 "…"）：与 truncate 的「已截断」标记语义不同，按调用方场景选用 */
    public static String ellipsis(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
