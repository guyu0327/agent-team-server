package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.Json;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * 运行日志采集设置：持久化于 app_settings（key=log.collect）。
 * enabled 默认 true（采集全部）；types 为空表示采集全部，非空表示只采集所选类型——
 * record() 在入队前过滤，关闭或未选中的类型不再落库（已入库的历史数据保留可查）。
 */
@Service
public class LogSettingsService {

    private static final String KEY = "log.collect";
    /** 采集设置缓存有效期：record() 每条日志都会问一次（高频路径），短 TTL + 保存即刷即可 */
    private static final long CACHE_TTL_MS = 5000;

    private final SettingsStore store;
    private final ObjectMapper mapper = Json.mapper();
    private volatile LogCollectSettings cache;
    private volatile long cacheAt;

    public LogSettingsService(SettingsStore store) {
        this.store = store;
    }

    public record LogCollectSettings(boolean enabled, List<String> types) {

        /** 首次读取/落库损坏时的默认值：开、采集全部 */
        public static LogCollectSettings defaults() {
            return new LogCollectSettings(true, List.of());
        }

        /** 该类型当前是否采集：开关开着且（未限定类型 或 类型在所选清单里） */
        public boolean allows(String type) {
            return enabled && (types == null || types.isEmpty() || types.contains(type));
        }
    }

    public LogCollectSettings load() {
        LogCollectSettings cached = cache;
        if (cached != null && System.currentTimeMillis() - cacheAt < CACHE_TTL_MS) {
            return cached;
        }
        String json = store.read(KEY);
        LogCollectSettings parsed;
        if (json == null) {
            parsed = LogCollectSettings.defaults();
        } else {
            try {
                LogCollectSettings raw = mapper.readValue(json, LogCollectSettings.class);
                List<String> types = raw.types() == null ? List.of() : raw.types();
                parsed = new LogCollectSettings(raw.enabled(), types);
            } catch (Exception e) {
                parsed = LogCollectSettings.defaults();
            }
        }
        cache = parsed;
        cacheAt = System.currentTimeMillis();
        return parsed;
    }

    public LogCollectSettings save(boolean enabled, List<String> types) {
        LogCollectSettings next = new LogCollectSettings(enabled,
                types == null ? List.of() : List.copyOf(new ArrayList<>(types)));
        persist(next);
        // 保存即刷缓存：设置页改动立即生效，不等 TTL
        cache = next;
        cacheAt = System.currentTimeMillis();
        return next;
    }

    private void persist(LogCollectSettings s) {
        try {
            store.write(KEY, mapper.writeValueAsString(s));
        } catch (Exception e) {
            throw new ApiException(500, "保存日志采集设置失败");
        }
    }
}
