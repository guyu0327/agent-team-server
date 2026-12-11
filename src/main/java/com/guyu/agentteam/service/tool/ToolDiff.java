package com.guyu.agentteam.service.tool;

import java.util.ArrayList;
import java.util.List;

/**
 * 文件工具 diff 卡片的文本对比（服务端算好，前端按行前缀着色渲染）：
 * edit_file 用入参 old_string/new_string；write_file 用写入前快照 vs 新内容
 * （无前像=新建，即全文新增）。行级 LCS 算最小差异，超限退化为整块替换
 * （旧全减新全加）；带 2 行上下文分块展示。产出形如：
 *   - 旧行
 *   + 新行
 *     未变上下文
 * 卡片是给人看的摘要而非精确补丁：输入 ≤4000 行、输出 ≤300 行、单行截 500 字。
 */
public final class ToolDiff {

    private static final int INPUT_LINE_MAX = 4000;
    private static final long CELL_MAX = 1_000_000L;
    private static final int OUTPUT_LINE_MAX = 300;
    private static final int LINE_MAX = 500;
    private static final int CONTEXT = 2;

    private ToolDiff() {
    }

    /**
     * 生成 diff 文本。oldText 为 null 视为新建；内容无变化、含二进制（\0）或两侧均为空
     * 返回 null（工具活动条目上不挂 diff）。
     */
    public static String build(String oldText, String newText) {
        String oldStr = oldText == null ? "" : oldText;
        String newStr = newText == null ? "" : newText;
        if (oldStr.equals(newStr)) {
            return null;
        }
        if (oldStr.indexOf('\0') >= 0 || newStr.indexOf('\0') >= 0) {
            return "（二进制内容，不生成对比）";
        }
        List<String> a = lines(oldStr);
        List<String> b = lines(newStr);
        List<String[]> ops = (a.size() <= INPUT_LINE_MAX && b.size() <= INPUT_LINE_MAX
                && (long) a.size() * (long) b.size() <= CELL_MAX)
                ? lcsOps(a, b)
                : coarseOps(a, b);
        return render(ops);
    }

    private static List<String> lines(String s) {
        List<String> out = new ArrayList<>();
        for (String line : s.split("\n", -1)) {
            // 去掉行尾 \r（CRLF），末尾空串不丢——末行有无换行会影响行数
            int end = line.length();
            if (end > 0 && line.charAt(end - 1) == '\r') {
                end--;
            }
            out.add(line.substring(0, end));
        }
        // split(-1) 会在文本以 \n 结尾时多出一个尾空串，它不代表真实一行，去掉
        if (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) {
            out.remove(out.size() - 1);
        }
        return out;
    }

    /** 行级 LCS 最小差异：顺序为「- 在前 + 在后」的 op 序列（marker, text）。
     * dp 为后缀口径（dp[i][j] = a[i:] 与 b[j:] 的 LCS），从 (0,0) 前向回走，
     * 产出的 op 天然按文档顺序，无需再反转。 */
    private static List<String[]> lcsOps(List<String> a, List<String> b) {
        int m = a.size(), n = b.size();
        int[][] dp = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                dp[i][j] = a.get(i).equals(b.get(j))
                        ? dp[i + 1][j + 1] + 1
                        : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        List<String[]> ops = new ArrayList<>();
        int i = 0, j = 0;
        while (i < m && j < n) {
            if (a.get(i).equals(b.get(j))) {
                ops.add(new String[]{" ", a.get(i)});
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                ops.add(new String[]{"-", a.get(i)});
                i++;
            } else {
                ops.add(new String[]{"+", b.get(j)});
                j++;
            }
        }
        while (i < m) {
            ops.add(new String[]{"-", a.get(i)});
            i++;
        }
        while (j < n) {
            ops.add(new String[]{"+", b.get(j)});
            j++;
        }
        return ops;
    }

    /** 超限退化：旧全减新全加（整块替换），不再计算对齐 */
    private static List<String[]> coarseOps(List<String> a, List<String> b) {
        List<String[]> ops = new ArrayList<>(a.size() + b.size());
        for (String s : a) {
            ops.add(new String[]{"-", s});
        }
        for (String s : b) {
            ops.add(new String[]{"+", s});
        }
        return ops;
    }

    /** 变更块 + 2 行上下文渲染，总行数封顶；超限截尾注明 */
    private static String render(List<String[]> ops) {
        // 收集变更行下标，按间距 ≤ 2*CONTEXT+1 合并成块
        List<int[]> hunks = new ArrayList<>();
        int prev = -1;
        for (int k = 0; k < ops.size(); k++) {
            if (!" ".equals(ops.get(k)[0])) {
                if (prev >= 0 && k - prev <= CONTEXT * 2 + 1 && !hunks.isEmpty()) {
                    hunks.get(hunks.size() - 1)[1] = k;
                } else {
                    hunks.add(new int[]{k, k});
                }
                prev = k;
            }
        }
        StringBuilder sb = new StringBuilder();
        int emitted = 0;
        boolean truncated = false;
        for (int h = 0; h < hunks.size(); h++) {
            int[] hk = hunks.get(h);
            int start = Math.max(0, hk[0] - CONTEXT);
            int end = Math.min(ops.size() - 1, hk[1] + CONTEXT);
            for (int k = start; k <= end; k++) {
                String marker = ops.get(k)[0];
                String text = ops.get(k)[1];
                if (text.length() > LINE_MAX) {
                    text = text.substring(0, LINE_MAX) + "…";
                }
                if (emitted >= OUTPUT_LINE_MAX) {
                    truncated = true;
                    break;
                }
                sb.append(marker).append(' ').append(text).append('\n');
                emitted++;
            }
            if (truncated) {
                break;
            }
            if (h < hunks.size() - 1 && emitted < OUTPUT_LINE_MAX) {
                sb.append("    ……\n");
                emitted++;
            }
        }
        if (truncated) {
            sb.append("……（diff 已截断）\n");
        }
        return sb.length() == 0 ? null : sb.toString();
    }
}
