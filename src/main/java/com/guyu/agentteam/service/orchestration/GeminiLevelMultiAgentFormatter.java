package com.guyu.agentteam.service.orchestration;

import com.google.genai.types.GenerateContentConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.gemini.formatter.GeminiMultiAgentFormatter;

/**
 * Gemini 3/4 代思考档位注入（群聊格式）：同 {@link GeminiLevelChatFormatter}，
 * 仅基类换成群聊 formatter——super.applyOptions 组装完署名历史后覆写 thinkingConfig 为 thinkingLevel。
 */
public class GeminiLevelMultiAgentFormatter extends GeminiMultiAgentFormatter {

    private final String thinkingLevel;

    public GeminiLevelMultiAgentFormatter(String thinkingLevel) {
        this.thinkingLevel = thinkingLevel;
    }

    @Override
    public void applyOptions(GenerateContentConfig.Builder builder, GenerateOptions options, GenerateOptions defaults) {
        super.applyOptions(builder, options, defaults);
        GeminiLevelChatFormatter.applyThinkingLevel(builder, thinkingLevel);
    }
}
