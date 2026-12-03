package com.guyu.agentteam.controller;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.service.StorageService;
import com.guyu.agentteam.service.StorageSettingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 工作区存储占用分析与清理（设置页「文件管理」入口的数据源） */
@RestController
@RequestMapping("/api/storage")
public class StorageController {

    private final StorageService storage;
    private final StorageSettingsService settings;

    public StorageController(StorageService storage, StorageSettingsService settings) {
        this.storage = storage;
        this.settings = settings;
    }

    /** 全部类别占用；带 category 参数时只扫该类（前端按类并行拉，谁先扫完谁先上屏） */
    @GetMapping("/usage")
    public Object usage(@RequestParam(required = false) String category) {
        if (category == null || category.isBlank()) {
            return storage.usage();
        }
        return storage.usageOf(category);
    }

    /** categories 必须是白名单类别（browser/computer/generated），olderThanDays 空=全部 */
    @PostMapping("/cleanup")
    public StorageService.CleanupResult cleanup(@RequestBody CleanupRequest req) {
        if (req == null || req.categories() == null || req.categories().isEmpty()) {
            throw new ApiException(400, "请选择要清理的类别");
        }
        return storage.cleanup(req.categories(), req.olderThanDays());
    }

    /** 清理量预估：同口径只扫不删，前端随勾选/天数变化动态展示 */
    @PostMapping("/estimate")
    public StorageService.CleanupResult estimate(@RequestBody CleanupRequest req) {
        if (req == null || req.categories() == null || req.categories().isEmpty()) {
            throw new ApiException(400, "请选择要清理的类别");
        }
        return storage.estimate(req.categories(), req.olderThanDays());
    }

    /** 类别内文件明细（文件选择清理用），按修改时间从旧到新 */
    @GetMapping("/files")
    public List<StorageService.FileEntry> files(@RequestParam String category) {
        return storage.listFiles(category);
    }

    /** 按明确文件路径清理：仅白名单类别目录内的文件生效，其余静默跳过 */
    @PostMapping("/cleanup-files")
    public StorageService.CleanupResult cleanupFiles(@RequestBody FilesRequest req) {
        return storage.cleanupPaths(req == null ? null : req.paths());
    }

    @GetMapping("/settings")
    public StorageSettingsService.StorageSettings settings() {
        return settings.load();
    }

    @PutMapping("/settings")
    public StorageSettingsService.StorageSettings updateSettings(@RequestBody SettingsRequest req) {
        return settings.save(req != null && req.enabled(), req == null ? 30 : req.retentionDays());
    }

    public record CleanupRequest(List<String> categories, Integer olderThanDays) {
    }

    public record FilesRequest(List<String> paths) {
    }

    public record SettingsRequest(boolean enabled, int retentionDays) {
    }
}
