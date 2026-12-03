package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Ids;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.entity.RoundStats;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.repository.RoundStatsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 回合统计：一轮回复（用户触发→done）的耗时 / 工具调用 / 被拒审批汇总。
 * 采集点全部经中心漏斗——ConversationStreamSupport 的工具活动与三类活动监听器计数，
 * OpApprovalService 拒绝路径计数；收尾随 done 事件实时下发并按轮落库
 * （last_message_id 挂到本轮最后一条消息，历史详情据此回显）。
 */
@Service
public class RoundStatsService {

    private static final Logger log = LoggerFactory.getLogger(RoundStatsService.class);

    private final RoundStatsRepository stats;
    private final MessageRepository messages;

    private static final class Counter {
        final long startAt = System.currentTimeMillis();
        final AtomicLong tools = new AtomicLong();
        final AtomicLong denied = new AtomicLong();
    }

    private final Map<String, Counter> active = new ConcurrentHashMap<>();

    public RoundStatsService(RoundStatsRepository stats, MessageRepository messages) {
        this.stats = stats;
        this.messages = messages;
    }

    /** 回合开始计时（回合会话级：含插话子回合与多应答者） */
    public void begin(String conversationId) {
        if (conversationId != null) {
            active.put(conversationId, new Counter());
        }
    }

    /** 记一次工具调用完成（成败都算） */
    public void tool(String conversationId) {
        Counter c = conversationId == null ? null : active.get(conversationId);
        if (c != null) {
            c.tools.incrementAndGet();
        }
    }

    /** 记一次审批被拒（用户拒绝 / 超时拒绝 / 后台未授权拒绝） */
    public void denied(String conversationId) {
        Counter c = conversationId == null ? null : active.get(conversationId);
        if (c != null) {
            c.denied.incrementAndGet();
        }
    }

    /**
     * 回合收尾：落库并返回实时下发的统计快照；无进行中的统计（如异常重入）返回 null。
     * endReason: done/stopped/error；trigger: user/task/channel
     */
    public Map<String, Object> finish(String conversationId, String endReason, String trigger, String responders) {
        Counter c = conversationId == null ? null : active.remove(conversationId);
        if (c == null) {
            return null;
        }
        try {
            long duration = System.currentTimeMillis() - c.startAt;
            RoundStats row = new RoundStats();
            row.setId(Ids.next());
            row.setConversationId(conversationId);
            messages.findTopByConversationIdOrderByCreatedAtDescIdDesc(conversationId)
                    .ifPresent(m -> row.setLastMessageId(m.getId()));
            row.setStartAt(c.startAt);
            row.setDurationMs(duration);
            row.setToolCalls(c.tools.get());
            row.setDeniedOps(c.denied.get());
            row.setResponders(responders);
            row.setEndReason(endReason);
            row.setTrigger(trigger);
            row.setCreatedAt(System.currentTimeMillis());
            stats.save(row);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("toolCalls", c.tools.get());
            out.put("deniedOps", c.denied.get());
            out.put("durationMs", duration);
            out.put("responders", responders == null ? "" : responders);
            out.put("endReason", endReason);
            return out;
        } catch (Exception e) {
            log.warn("回合统计落库失败：{}", e.toString(), e);
            return null;
        }
    }

    /** 会话的最近回合统计（历史详情回显用） */
    public List<RoundStats> byConversation(String conversationId) {
        return stats.findByConversationIdOrderByStartAtDesc(conversationId);
    }
}
