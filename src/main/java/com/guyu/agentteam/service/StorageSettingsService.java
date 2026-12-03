package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.Json;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * 存储空间自动清理设置：持久化于 app_settings（key=storage.auto）。
 * enabled 默认 false——截图/生图被历史消息引用着，自动删等于悄悄弄坏旧消息的查看能力，
 * 是否接受该取舍由用户自行开启。retentionDays 为保留天数，超出即删。
 * lastRunDate/lastDeleted/lastFreedBytes 记录最近一次自动清理结果供设置页回显。
 */
@Service
public class StorageSettingsService {

    private static final String KEY = "storage.auto";

    /** retentionDays 允许的最小值：再小误删风险大（刚发的消息引用还热着） */
    public static final int MIN_RETENTION_DAYS = 1;

    private final SettingsStore store;
    private final ObjectMapper mapper = Json.mapper();

    public StorageSettingsService(SettingsStore store) {
        this.store = store;
    }

    public record StorageSettings(boolean enabled, int retentionDays,
                                  String lastRunDate, long lastDeleted, long lastFreedBytes) {

        /** 首次读取/落库损坏时的默认值：关、保留 30 天 */
        public static StorageSettings defaults() {
            return new StorageSettings(false, 30, null, 0, 0);
        }

        public StorageSettings withResult(String runDate, long deleted, long freedBytes) {
            return new StorageSettings(enabled, retentionDays, runDate, deleted, freedBytes);
        }
    }

    public StorageSettings load() {
        String json = store.read(KEY);
        if (json == null) {
            return StorageSettings.defaults();
        }
        try {
            StorageSettings raw = mapper.readValue(json, StorageSettings.class);
            return new StorageSettings(raw.enabled(),
                    Math.max(MIN_RETENTION_DAYS, raw.retentionDays()),
                    raw.lastRunDate(), raw.lastDeleted(), raw.lastFreedBytes());
        } catch (Exception e) {
            return StorageSettings.defaults();
        }
    }

    public StorageSettings save(boolean enabled, int retentionDays) {
        StorageSettings cur = load();
        StorageSettings next = new StorageSettings(enabled,
                Math.max(MIN_RETENTION_DAYS, retentionDays),
                cur.lastRunDate(), cur.lastDeleted(), cur.lastFreedBytes());
        persist(next);
        return next;
    }

    /** 自动清理执行完回写结果；失败仅吞掉（清理结果不关键，不该打断清理线程） */
    public void recordResult(String runDate, long deleted, long freedBytes) {
        try {
            persist(load().withResult(runDate, deleted, freedBytes));
        } catch (Exception ignored) {
        }
    }

    private void persist(StorageSettings s) {
        try {
            store.write(KEY, mapper.writeValueAsString(s));
        } catch (Exception e) {
            throw new ApiException(500, "保存存储设置失败");
        }
    }
}
