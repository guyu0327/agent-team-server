package com.guyu.agentteam.dto;

import java.util.List;

/**
 * 模型能力目录单条条目（规格库页列表展示）：
 * id=目录键（小写规范名）；reasoning=是否推理模型；
 * efforts=官方档位集（低→高有序，∩五档）；budget=官方预算区间 [min,max]（可空）；
 * context/output=官方上下文与最大输出 token 上限（可空）；inputMods=除文本外的输入模态（可空）；
 * toolCall=是否支持函数调用、temperature=是否接受温度参数（均官方标注，可空）；
 * releaseDate=官方发布日期 YYYY-MM-DD（可空）；priceIn/priceOut=每百万 tokens 输入/输出价格（美元，可空）。
 */
public record ModelCatalogEntryDto(String id, boolean reasoning, List<String> efforts, int[] budget,
                                   Long context, Long output, List<String> inputMods,
                                   Boolean toolCall, Boolean temperature, String releaseDate,
                                   Double priceIn, Double priceOut) {
}
