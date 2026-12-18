package com.guyu.agentteam.service.orchestration;

import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.ThinkingConfig;
import com.google.genai.types.ThinkingLevel;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.gemini.formatter.GeminiChatFormatter;

/**
 * Gemini 3/4 代思考档位注入（单聊格式）。
 * 框架 GeminiChatFormatter 只消费 thinkingBudget（预算制，2.5 代参数），而 3/4 代官方参数是
 * thinkingLevel（档位枚举），GenerateOptions 又无对应字段、Gemini 扩展不读 additionalBodyParams——
 * 字节码三处已核。故以子类在 super 组装完毕后覆写 thinkingConfig 为 thinkingLevel。
 * ThinkingLevel 直接用字符串构造（SDK 枚举尚无 xhigh），序列化按原样出线。
 */
public class GeminiLevelChatFormatter extends GeminiChatFormatter {

    private final String thinkingLevel;

    public GeminiLevelChatFormatter(String thinkingLevel) {
        this.thinkingLevel = thinkingLevel;
    }

    @Override
    public void applyOptions(GenerateContentConfig.Builder builder, GenerateOptions options, GenerateOptions defaults) {
        super.applyOptions(builder, options, defaults);
        applyThinkingLevel(builder, thinkingLevel);
    }

    /** 档位注入：thinkingLevel + includeThoughts（与预算路径的 includeThoughts(true) 行为对齐） */
    static void applyThinkingLevel(GenerateContentConfig.Builder builder, String level) {
        builder.thinkingConfig(ThinkingConfig.builder()
                .thinkingLevel(new ThinkingLevel(level))
                .includeThoughts(true)
                .build());
    }
}
