package com.guyu.agentteam.controller;

import com.guyu.agentteam.entity.BackgroundTask;
import com.guyu.agentteam.service.BackgroundTaskManager;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 后台任务 REST：前端任务面板用。
 * GET 拉本会话全量（打开面板时拉取，后续靠 bgtask_end 事件增量更新）；
 * DELETE 是用户手动终止——用户操作不经过模型审批链，直接树杀。
 */
@RestController
public class BackgroundTaskController {

    private final BackgroundTaskManager manager;

    public BackgroundTaskController(BackgroundTaskManager manager) {
        this.manager = manager;
    }

    @GetMapping("/api/conversations/{id}/background-tasks")
    public List<BackgroundTask> list(@PathVariable String id) {
        return manager.listForConversation(id);
    }

    @DeleteMapping("/api/background-tasks/{taskId}")
    @ResponseStatus(HttpStatus.OK)
    public Map<String, Object> stop(@PathVariable String taskId) {
        return Map.of("result", manager.stop(taskId));
    }
}
