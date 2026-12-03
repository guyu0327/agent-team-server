package com.guyu.agentteam.controller;

import com.guyu.agentteam.dto.LogDto;
import com.guyu.agentteam.dto.LogPageDto;
import com.guyu.agentteam.repository.AppLogRepository;
import com.guyu.agentteam.service.AppLogService;
import com.guyu.agentteam.service.LogSettingsService;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 运行日志：查询/采集设置/手动清理（前端「设置-数据管理-查看日志」） */
@RestController
@RequestMapping("/api/logs")
public class LogController {

    private static final int MAX_PAGE_SIZE = 200;

    private final AppLogRepository logs;
    private final AppLogService logService;
    private final LogSettingsService collectSettings;

    public LogController(AppLogRepository logs, AppLogService logService, LogSettingsService collectSettings) {
        this.logs = logs;
        this.logService = logService;
        this.collectSettings = collectSettings;
    }

    @GetMapping
    public LogPageDto list(@RequestParam(required = false) String type,
                           @RequestParam(required = false) Long from,
                           @RequestParam(required = false) Long to,
                           @RequestParam(defaultValue = "1") int page,
                           @RequestParam(defaultValue = "50") int pageSize) {
        int size = Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE);
        int index = Math.max(page, 1) - 1;
        long fromAt = from == null ? 0L : from;
        long toAt = to == null ? Long.MAX_VALUE : to;
        List<LogDto> list = logs.search(blankToNull(type), fromAt, toAt, PageRequest.of(index, size + 1))
                .stream().map(LogDto::from).toList();
        boolean hasMore = list.size() > size;
        return new LogPageDto(hasMore ? list.subList(0, size) : list, hasMore);
    }

    // ---------- 采集设置：开关 + 类型白名单（空＝全部） ----------

    @GetMapping("/settings")
    public LogSettingsService.LogCollectSettings settings() {
        return collectSettings.load();
    }

    @PutMapping("/settings")
    public LogSettingsService.LogCollectSettings updateSettings(@RequestBody SettingsRequest req) {
        return collectSettings.save(req.enabled(), req.types());
    }

    public record SettingsRequest(boolean enabled, List<String> types) {
    }

    // ---------- 手动清理：types 空＝全部类型，olderThanDays 空＝不限时间 ----------

    @PostMapping("/cleanup")
    public Map<String, Integer> cleanup(@RequestBody CleanupRequest req) {
        return Map.of("removed", logService.cleanup(req.types(), req.olderThanDays()));
    }

    /** 清理量预估：同口径只数不删，前端选中后实时回显「将清理 N 条」 */
    @PostMapping("/cleanup-estimate")
    public Map<String, Long> cleanupEstimate(@RequestBody CleanupRequest req) {
        return Map.of("count", logService.cleanupEstimate(req.types(), req.olderThanDays()));
    }

    public record CleanupRequest(List<String> types, Integer olderThanDays) {
    }

    private String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
