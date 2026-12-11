package com.guyu.agentteam.service;

import com.guyu.agentteam.entity.AppLog;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.entity.ScheduledTask;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.repository.ConversationMemberRepository;
import com.guyu.agentteam.repository.ConversationRepository;
import com.guyu.agentteam.repository.MessageRepository;
import com.guyu.agentteam.repository.ScheduledTaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 定时任务触发排期单测（模型无关）：周期任务成功触发后必须按事务里推进的 nextRunAt
 * 重排——快照收尾排期曾是 2026-12-11 日任务每分钟重跑的根因；另覆盖忙碌顺延与开轮
 * 撞车两条顺延路径。真实端到端（到点触发一轮任务回合）由联网冒烟覆盖。
 */
class ScheduledTaskServiceTest {

    private final ScheduledTaskRepository tasks = mock(ScheduledTaskRepository.class);
    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final MessageRepository messages = mock(MessageRepository.class);
    private final MessageService messageService = mock(MessageService.class);
    private final AppLogService appLogs = mock(AppLogService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ChatStreamService> chatStream = mock(ObjectProvider.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ConversationService> conversationService = mock(ObjectProvider.class);
    private final ChatStreamService stream = mock(ChatStreamService.class);

    /** 任务行内存账本：save 存副本、findById 每次返回新副本——忠实模拟 JPA 游离实例，
     *  否则事务里改的 fresh 与收尾读的 t 是同一对象，回归无法复现 */
    private final AtomicReference<ScheduledTask> row = new AtomicReference<>();

    /** appLogs 全量留档（type|conversationId|content），断言与失败诊断都用 */
    private final List<String> logs = new CopyOnWriteArrayList<>();

    private ScheduledTaskService service;

    @BeforeEach
    void setUp() {
        row.set(null);
        logs.clear();
        Mockito.doAnswer(inv -> {
            logs.add(inv.getArgument(0) + "|" + inv.getArgument(1) + "|" + inv.getArgument(3));
            return null;
        }).when(appLogs).record(anyString(), any(), any(), anyString());
        when(tasks.save(any())).thenAnswer(inv -> {
            ScheduledTask t = inv.getArgument(0);
            row.set(copyOf(t));
            return t;
        });
        when(tasks.findById(anyString())).thenAnswer(inv -> {
            ScheduledTask cur = row.get();
            return cur == null ? Optional.empty() : Optional.of(copyOf(cur));
        });
        when(tasks.existsById(anyString())).thenAnswer(inv ->
                row.get() != null && row.get().getId().equals(inv.getArgument(0)));
        Mockito.doAnswer(inv -> {
            row.set(null);
            return null;
        }).when(tasks).delete(any(ScheduledTask.class));
        when(conversations.findById("c1")).thenReturn(Optional.of(conv()));
        when(messages.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(messageService.createUserMessage(any(), anyString(), anyList())).thenAnswer(inv -> {
            Message m = new Message();
            m.setContent(inv.getArgument(1));
            return m;
        });
        when(chatStream.getIfAvailable()).thenReturn(stream);
        when(conversationService.getIfAvailable()).thenReturn(null);
        service = new ScheduledTaskService(tasks, conversations, members, agents, messages,
                messageService, appLogs, chatStream, conversationService,
                new TransactionTemplate(noopTxManager()));
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    private static PlatformTransactionManager noopTxManager() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) throws TransactionException {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) throws TransactionException {
            }

            @Override
            public void rollback(TransactionStatus status) throws TransactionException {
            }
        };
    }

    /** 逐字段复制：模拟 JPA 每次查询/保存产出的独立实例 */
    private static ScheduledTask copyOf(ScheduledTask t) {
        ScheduledTask c = new ScheduledTask();
        c.setId(t.getId());
        c.setConversationId(t.getConversationId());
        c.setAgentId(t.getAgentId());
        c.setName(t.getName());
        c.setContent(t.getContent());
        c.setKind(t.getKind());
        c.setRunAt(t.getRunAt());
        c.setTimeOfDay(t.getTimeOfDay());
        c.setDaysOfWeek(t.getDaysOfWeek());
        c.setIntervalMinutes(t.getIntervalMinutes());
        c.setNextRunAt(t.getNextRunAt());
        c.setLastRunAt(t.getLastRunAt());
        c.setStatus(t.getStatus());
        c.setCatchUp(t.isCatchUp());
        c.setMode(t.getMode());
        c.setAutoWrite(t.isAutoWrite());
        c.setAutoShell(t.isAutoShell());
        c.setAutoBrowser(t.isAutoBrowser());
        c.setCreatedAt(t.getCreatedAt());
        return c;
    }

    private static Conversation conv() {
        Conversation c = new Conversation();
        c.setId("c1");
        c.setType("single");
        c.setCategory("task");
        return c;
    }

    private ScheduledTask dueDailyTask() {
        ScheduledTask t = new ScheduledTask();
        t.setId("t1");
        t.setConversationId("c1");
        t.setAgentId("a1");
        t.setName("回归单测");
        t.setContent("什么都不做，直接结束。");
        t.setKind(ScheduledTask.KIND_DAILY);
        t.setTimeOfDay("10:00");
        t.setStatus(ScheduledTask.STATUS_ACTIVE);
        t.setNextRunAt(System.currentTimeMillis() - 1000); // 已到点
        row.set(copyOf(t));
        return t;
    }

    private void await(Supplier<Boolean> cond) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end) {
            if (Boolean.TRUE.equals(cond.get())) {
                return;
            }
            Thread.sleep(50);
        }
        assertTrue(false, "条件 5 秒内未满足，日志: " + logs);
    }

    private boolean hasLog(String fragment) {
        return logs.stream().anyMatch(l -> l.contains(fragment));
    }

    @Test
    void dailyFireReschedulesByFreshRowWithoutImmediateRefire() throws Exception {
        dueDailyTask();
        when(stream.isRunning("c1")).thenReturn(false);
        when(stream.stream(any(), any(), any())).thenReturn(true);

        service.runSafely("t1");
        await(() -> hasLog("「回归单测」触发"));
        // 回归期表现：收尾用旧快照（nextRunAt=已到点）算出 delay=0 立即重触发，
        // 同一瞬间第二次 fire。修复后只应有这一次开轮
        Thread.sleep(1500);
        verify(stream, times(1)).stream(any(), any(), any());
        assertTrue(!hasLog("顺延"), "不应出现顺延日志，实际: " + logs);
        // nextRunAt 按 daily 推进到未来某个 10:00，绝不是 +1 分钟
        Long next = row.get() == null ? null : row.get().getNextRunAt();
        assertTrue(next != null && next > System.currentTimeMillis() + 5 * 60_000,
                "nextRunAt 应推进到明天，实际: " + next);
        assertEquals(1, logs.stream().filter(l -> l.contains(AppLog.TYPE_TASK + "|") && l.contains("触发")).count());
    }

    @Test
    void busyConversationDefersOneMinuteWithoutRound() throws Exception {
        dueDailyTask();
        when(stream.isRunning("c1")).thenReturn(true);

        service.runSafely("t1");
        await(() -> hasLog("触发时会话忙碌，已顺延 1 分钟"));
        verify(stream, never()).stream(any(), any(), any());
        Long next = row.get() == null ? null : row.get().getNextRunAt();
        assertTrue(next != null && next > System.currentTimeMillis() + 50_000
                        && next < System.currentTimeMillis() + 90_000,
                "顺延后 nextRunAt 应为约 +1 分钟，实际: " + next);
    }

    @Test
    void streamCollisionDefersOneMinute() throws Exception {
        dueDailyTask();
        when(stream.isRunning("c1")).thenReturn(false);
        when(stream.stream(any(), any(), any())).thenReturn(false); // 开轮 putIfAbsent 撞车

        service.runSafely("t1");
        await(() -> hasLog("开轮时撞上新回合，已顺延 1 分钟"));
        verify(stream, times(1)).stream(any(), any(), any());
        Long next = row.get() == null ? null : row.get().getNextRunAt();
        assertTrue(next != null && next > System.currentTimeMillis() + 50_000
                        && next < System.currentTimeMillis() + 90_000,
                "撞车顺延后 nextRunAt 应为约 +1 分钟，实际: " + next);
    }

    @Test
    void onceTaskCompletesWithoutReschedule() throws Exception {
        ScheduledTask t = dueDailyTask();
        t.setKind(ScheduledTask.KIND_ONCE);
        t.setRunAt(System.currentTimeMillis() - 1000);
        t.setNextRunAt(null);
        t.setTimeOfDay(null);
        row.set(copyOf(t));
        when(stream.isRunning("c1")).thenReturn(false);
        when(stream.stream(any(), any(), any())).thenReturn(true);

        service.runSafely("t1");
        await(() -> hasLog("「回归单测」触发"));
        assertEquals(ScheduledTask.STATUS_DONE, row.get().getStatus());
        assertNull(row.get().getNextRunAt());
    }
}
