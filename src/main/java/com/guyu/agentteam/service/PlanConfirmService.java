package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Ids;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.AppLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 任务计划确认：编排协作（create_team/delegate）前由编排者 submit_plan 提交计划，
 * 弹计划卡片等用户决定——批准后本轮放行，取消/超时（5 分钟）按取消处理。
 * 会话级开关（conversations.planConfirm，默认开）在工具门禁处判定；后台轮不适用。
 */
@Service
public class PlanConfirmService {

    private static final Logger log = LoggerFactory.getLogger(PlanConfirmService.class);
    /** 等待决定的时长：计划阅读通常比审批卡慢，给足 5 分钟 */
    private static final long WAIT_MILLIS = 5 * 60 * 1000L;

    public static final String DECISION_APPROVE = "approve";
    public static final String DECISION_CANCEL = "cancel";

    private final AppLogService appLogs;
    private final ConversationStreamSupport support;

    private final Map<String, PendingPlan> pending = new ConcurrentHashMap<>();

    private static final class PendingPlan {
        final CompletableFuture<String> future = new CompletableFuture<>();
        final String conversationId;

        PendingPlan(String conversationId) {
            this.conversationId = conversationId;
        }
    }

    public PlanConfirmService(AppLogService appLogs, ConversationStreamSupport support) {
        this.appLogs = appLogs;
        this.support = support;
    }

    /** 提交计划并阻塞等待用户决定；返回是否批准（取消与超时都算未批准）。客户端断开按取消收场 */
    public boolean submit(SseEmitter emitter, Agent agent, String conversationId, String plan) {
        String requestId = Ids.next();
        PendingPlan pr = new PendingPlan(conversationId);
        pending.put(requestId, pr);
        try {
            Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("requestId", requestId);
            payload.put("conversationId", conversationId);
            payload.put("agentId", agent.getId());
            payload.put("agentName", agent.getName());
            payload.put("plan", plan);
            // 等待上限给前端渲染倒计时（超时按取消处理）
            payload.put("waitSeconds", WAIT_MILLIS / 1000);
            support.send(emitter, "plan_request", payload);
            appLogs.record(AppLog.TYPE_OP_REQUEST, conversationId, agent.getId(), "提交执行计划待确认");
            String decision;
            try {
                decision = pr.future.get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                decision = null;
            }
            boolean approved = DECISION_APPROVE.equals(decision);
            String note = approved ? "「批准执行计划」" : decision == null ? "「计划确认超时，按取消处理」" : "「取消执行计划」";
            appLogs.record(AppLog.TYPE_OP_DECISION, conversationId, agent.getId(),
                    note + "（计划前 120 字）" + truncate(plan, 120));
            return approved;
        } finally {
            pending.remove(requestId);
        }
    }

    /** 用户对计划卡的决定；请求不存在（已超时/已终止）返回 false 由前端提示 */
    public boolean answer(String requestId, String decision) {
        PendingPlan pr = pending.get(requestId);
        if (pr == null) {
            return false;
        }
        pr.future.complete(DECISION_APPROVE.equals(decision) ? DECISION_APPROVE : DECISION_CANCEL);
        return true;
    }

    /** 终止协作/讨论时按取消唤醒该会话所有待确认计划，前端同步关闭卡片 */
    public void cancelAllForConversation(String conversationId) {
        for (Map.Entry<String, PendingPlan> e : pending.entrySet()) {
            if (e.getValue().conversationId.equals(conversationId)) {
                e.getValue().future.complete(DECISION_CANCEL);
                pending.remove(e.getKey());
            }
        }
    }

    private static String truncate(String s, int max) {
        String flat = s == null ? "" : s.replace("\r\n", "\n").replace("\n", " ").strip();
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }
}
