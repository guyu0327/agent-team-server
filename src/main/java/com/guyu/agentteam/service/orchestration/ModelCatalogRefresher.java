package com.guyu.agentteam.service.orchestration;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;

/**
 * 模型能力目录启动刷新：应用就绪后后台线程异步执行（不阻塞启动）。
 * TTL 内免流量，到期才拉取 models.dev；失败静默（错误只进日志），
 * 由 ModelCatalog 内部兜底保留旧快照。
 *
 * 运行时快照目录由启动器传 --app.catalog.dir=<userData>/data/catalog（与 db/bgtasks 同区），
 * 在 Bean 初始化即注入（早于 Tomcat 对外服务），避免 HTTP 先到用了相对路径默认值。
 */
@Component
public class ModelCatalogRefresher {

    private static final Logger log = LoggerFactory.getLogger(ModelCatalogRefresher.class);

    private final String catalogDir;

    public ModelCatalogRefresher(@Value("${app.catalog.dir:}") String catalogDir) {
        this.catalogDir = catalogDir;
    }

    @PostConstruct
    void configure() {
        ModelCatalog.configureOverrideDir(catalogDir);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        CompletableFuture.runAsync(() -> {
            try {
                ModelCatalog.refreshIfStale();
            } catch (Exception e) {
                log.warn("模型能力目录启动刷新异常", e);
            }
        });
    }
}
