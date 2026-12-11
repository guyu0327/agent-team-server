package com.guyu.agentteam.service;

import com.guyu.agentteam.entity.BackgroundTask;
import com.guyu.agentteam.entity.Conversation;
import com.guyu.agentteam.entity.Message;
import com.guyu.agentteam.repository.BackgroundTaskRepository;
import com.guyu.agentteam.repository.ConversationRepository;
import com.guyu.agentteam.repository.MessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 后台任务管理器单测（模型无关）：自然退出的状态与唤醒、手动终止不唤醒、忙碌并入附注、
 * 日志尾部读取、彻底删除清理。真实端到端（run_in_background → 自动唤醒回合）由联网冒烟覆盖。
 */
class BackgroundTaskManagerTest {

    private final BackgroundTaskRepository tasks = mock(BackgroundTaskRepository.class);
    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final MessageRepository messages = mock(MessageRepository.class);
    private final MessageService messageService = mock(MessageService.class);
    private final AppLogService appLogs = mock(AppLogService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ChatStreamService> chatStream = mock(ObjectProvider.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<com.guyu.agentteam.service.orchestration.OrchestrationService> orchestration =
            mock(ObjectProvider.class);
    private final ChatStreamService stream = mock(ChatStreamService.class);
    private final ConversationStreamSupport support = mock(ConversationStreamSupport.class);

    private BackgroundTaskManager manager;

    /** 任务行内存账本：模拟 JPA save/find，让 finalize 能读回自己写的行 */
    private final Map<String, BackgroundTask> ledger = new ConcurrentHashMap<>();

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp() {
        ledger.clear();
        // appLog 打到 stderr：flushWake/终结的异常路径会走这里，测试失败时能看到真实原因
        Mockito.doAnswer(inv -> {
            System.err.println("[APPLOG] " + inv.getArgument(0) + " | " + inv.getArgument(3));
            return null;
        }).when(appLogs).record(anyString(), any(), any(), anyString());
        when(tasks.save(any())).thenAnswer(inv -> {
            BackgroundTask t = inv.getArgument(0);
            ledger.put(t.getId(), t);
            return t;
        });
        when(tasks.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(ledger.get(inv.getArgument(0))));
        Mockito.doAnswer(inv -> {
            BackgroundTask t = inv.getArgument(0);
            ledger.remove(t.getId());
            return null;
        }).when(tasks).delete(any(BackgroundTask.class));
        when(tasks.findByStatus(anyString())).thenAnswer(inv ->
                ledger.values().stream().filter(t -> t.getStatus().equals(inv.getArgument(0))).toList());
        when(tasks.findByConversationIdOrderByStartedAtDesc(anyString())).thenAnswer(inv ->
                ledger.values().stream().filter(t -> t.getConversationId().equals(inv.getArgument(0)))
                        .sorted((a, b) -> Long.compare(b.getStartedAt(), a.getStartedAt())).toList());
        when(tasks.findByConversationIdAndStatus(anyString(), anyString())).thenAnswer(inv ->
                ledger.values().stream().filter(t -> t.getConversationId().equals(inv.getArgument(0))
                        && t.getStatus().equals(inv.getArgument(1))).toList());
        when(chatStream.getIfAvailable()).thenReturn(stream);
        // 编排注册表探针无实例：busy() 只按回复轮判定（与既有用例行为一致）
        when(orchestration.getIfAvailable()).thenReturn(null);
        // 触发消息要把内容带上（flushWake 传给 stream 的消息内容即唤醒文本）；
        // 后台任务唤醒走 4 参 senderId 重载，stub 必须对上（3 参 stub 匹配不上返回 null → NPE 误判 merged）
        when(messageService.createUserMessage(any(), anyString(), any(), anyString())).thenAnswer(inv -> {
            Message m = new Message();
            m.setContent(inv.getArgument(1));
            return m;
        });
        manager = new BackgroundTaskManager(tasks, conversations, messages, messageService, appLogs,
                chatStream, orchestration, support, tmp.toString(), tmp.resolve("bgtasks").toString());
    }

    private void await(Supplier<Boolean> cond) throws Exception {
        long end = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < end) {
            if (Boolean.TRUE.equals(cond.get())) {
                return;
            }
            Thread.sleep(200);
        }
        assertTrue(false, "条件在 20 秒内未满足");
    }

    private Conversation conv(String id) {
        Conversation c = new Conversation();
        c.setId(id);
        c.setType("single");
        c.setCategory("chat");
        return c;
    }

    @Test
    void naturalExitMarksSucceededAndWakesIdleConversation() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> wakeContent = new java.util.concurrent.atomic.AtomicReference<>("");
        when(conversations.findById("c1")).thenReturn(Optional.of(conv("c1")));
        when(stream.isRunning("c1")).thenReturn(false);
        when(stream.stream(any(), any(), any())).thenAnswer(inv -> {
            Message m = inv.getArgument(2);
            wakeContent.set(m.getContent());
            return true;
        });

        BackgroundTask t = manager.start("c1", "a1", "echo bg-hello-marker", "单测任务", null);
        assertEquals(BackgroundTask.STATUS_RUNNING, t.getStatus());
        assertNotNull(t.getPid());

        await(() -> BackgroundTask.STATUS_SUCCEEDED.equals(
                ledger.get(t.getId()) == null ? null : ledger.get(t.getId()).getStatus()));
        assertEquals(0, ledger.get(t.getId()).getExitCode());
        // 唤醒：聚合窗口 2 秒后走自主回合通道（wakeStatus 先行，sent=回合已触发）
        await(() -> BackgroundTask.WAKE_SENT.equals(ledger.get(t.getId()).getWakeStatus())
                || BackgroundTask.WAKE_MERGED.equals(ledger.get(t.getId()).getWakeStatus()));
        assertTrue(wakeContent.get().contains("bg-hello-marker"),
                "唤醒消息应含命令输出，实际: " + wakeContent.get() + "，wakeStatus: " + ledger.get(t.getId()).getWakeStatus());
        assertTrue(wakeContent.get().contains("后台任务结束"));
        assertEquals(BackgroundTask.WAKE_SENT, ledger.get(t.getId()).getWakeStatus());
        // 日志文件在且含输出
        Path log = Path.of(ledger.get(t.getId()).getOutputPath());
        assertTrue(Files.exists(log));
        assertTrue(Files.readString(log).contains("bg-hello-marker"));
    }

    @Test
    void failedExitRecordsFailure() throws Exception {
        when(conversations.findById("c1")).thenReturn(Optional.of(conv("c1")));
        when(stream.isRunning("c1")).thenReturn(true); // 忙碌：走并入，顺便覆盖 merge 分支

        BackgroundTask t = manager.start("c1", "a1", "exit 7", "失败单测", null);
        await(() -> BackgroundTask.STATUS_FAILED.equals(
                ledger.get(t.getId()) == null ? null : ledger.get(t.getId()).getStatus()));
        assertEquals(7, ledger.get(t.getId()).getExitCode());
        // 聚合窗口 2 秒后并入附注（wakeStatus 变 merged 即可 peek，drain 是消费动作）
        await(() -> BackgroundTask.WAKE_MERGED.equals(ledger.get(t.getId()).getWakeStatus()));
        String notes = manager.drainMergeNotes("c1");
        assertNotNull(notes);
        assertTrue(notes.contains("退出码 7"));
        // 再取应为空（取走即清）
        assertNull(manager.drainMergeNotes("c1"));
    }

    @Test
    void stopMarksStoppedWithoutWake() throws Exception {
        BackgroundTask t = manager.start("c1", "a1", "ping -n 30 127.0.0.1", "长任务", null);
        String result = manager.stop(t.getId());
        assertTrue(result.contains("已向进程树发送终止"));
        await(() -> BackgroundTask.STATUS_STOPPED.equals(
                ledger.get(t.getId()) == null ? null : ledger.get(t.getId()).getStatus()));
        assertEquals(BackgroundTask.WAKE_NONE, ledger.get(t.getId()).getWakeStatus());
        // 停 5 秒后不应有任何唤醒回合触发（聚合窗口 2 秒早已过）
        Thread.sleep(3000);
        verify(stream, never()).stream(any(), any(), any());
    }

    @Test
    void describeWithTailReadsOutput() throws Exception {
        BackgroundTask t = manager.start("c1", "a1", "echo tail-probe-9137", null, null);
        await(() -> ledger.get(t.getId()) != null && !BackgroundTask.STATUS_RUNNING.equals(ledger.get(t.getId()).getStatus()));
        String desc = manager.describeWithTail(t.getId(), 500);
        assertTrue(desc.contains("tail-probe-9137"));
        assertTrue(desc.contains("输出文件"));
    }

    @Test
    void purgeRemovesRowsAndLogFiles() throws Exception {
        BackgroundTask t = manager.start("c1", "a1", "echo purge-probe", null, null);
        await(() -> ledger.get(t.getId()) != null && !BackgroundTask.STATUS_RUNNING.equals(ledger.get(t.getId()).getStatus()));
        Path log = Path.of(ledger.get(t.getId()).getOutputPath());
        assertTrue(Files.exists(log));
        manager.purgeByConversation("c1");
        assertTrue(ledger.values().stream().noneMatch(x -> x.getConversationId().equals("c1")));
        assertTrue(Files.notExists(log));
    }

    @Test
    void resolveCwdRejectsEscape() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> manager.start("c1", "a1", "echo x", null, "../outside"));
    }
}
