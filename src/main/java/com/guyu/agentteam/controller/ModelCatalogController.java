package com.guyu.agentteam.controller;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.dto.ModelCatalogEntryDto;
import com.guyu.agentteam.dto.ModelCatalogStatusDto;
import com.guyu.agentteam.service.orchestration.ModelCatalog;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 模型能力目录（models.dev 快照）管理：状态查看 / 立即刷新 / 重置为内置目录。
 * 刷新与重置内部全程失败兜底——只影响目录数据，不影响对话主链路。
 */
@RestController
@RequestMapping("/api/model-catalog")
public class ModelCatalogController {

    @GetMapping("/status")
    public ModelCatalogStatusDto status() {
        return toDto(ModelCatalog.status());
    }

    /** 全量条目（按 id 字典序）：规格库页列表展示 */
    @GetMapping("/entries")
    public List<ModelCatalogEntryDto> entries() {
        return ModelCatalog.entries().stream()
                .map(e -> new ModelCatalogEntryDto(e.id(), e.reasoning(), e.efforts(), e.budget(),
                        e.context(), e.output(), e.inputMods(), e.toolCall(), e.temperature(), e.releaseDate(),
                        e.priceIn(), e.priceOut()))
                .toList();
    }

    /** 立即刷新：拉取 models.dev 原始数据，Java 端瘦身写盘热替换；失败抛 502（消息短、详情进日志） */
    @PostMapping("/refresh")
    public ModelCatalogStatusDto refresh() {
        String err = ModelCatalog.refresh();
        if (err != null) {
            throw ApiException.upstream(err);
        }
        return toDto(ModelCatalog.status());
    }

    /** 重置：删除运行时刷新产物，回落随版本内置的快照 */
    @PostMapping("/reset")
    public ModelCatalogStatusDto reset() {
        return toDto(ModelCatalog.reset());
    }

    private static ModelCatalogStatusDto toDto(ModelCatalog.Status s) {
        return new ModelCatalogStatusDto(s.count(), s.generated(), s.overrideActive());
    }
}
