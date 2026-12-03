package com.guyu.agentteam.service.orchestration;

import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.service.ModelPresetService;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.JdkHttpTransport;
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicChatFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicMultiAgentFormatter;
import io.agentscope.extensions.model.gemini.GeminiChatModel;
import io.agentscope.extensions.model.gemini.formatter.GeminiChatFormatter;
import io.agentscope.extensions.model.gemini.formatter.GeminiMultiAgentFormatter;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import io.agentscope.extensions.model.openai.formatter.OpenAIMultiAgentFormatter;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** 用智能体关联的模型预设按协议格式（OpenAI 兼容 / Anthropic / Gemini）构建 AgentScope 对话模型 */
@Component
public class AgentModelFactory {

    /**
     * 框架传输层默认 readTimeout/responseTimeout 均仅 5 分钟，会把单次流式模型调用
     * （长输出/慢供应商）在 300 秒掐断，与协作成员轮上限（120 分钟）不匹配。
     * 两项放开到同量级作为保险（此前 300 秒中止的主因是工具执行层的 TOOL_DEFAULTS，
     * 在各 ReActAgent 构建处以 toolExecutionConfig 放开）；流中途静默仍按框架
     * 默认 5 分钟判死（真死连接不该久等）。
     * 仅作用于 OpenAI 扩展（JdkHttpTransport）；Anthropic/Gemini 扩展走官方 SDK
     * 自带客户端，超时由 SDK 默认值控制，此处不接管。
     */
    private static final HttpTransport MODEL_TRANSPORT = JdkHttpTransport.builder()
            .config(HttpTransportConfig.builder()
                    .responseTimeout(Duration.ofMinutes(120))
                    .readTimeout(Duration.ofMinutes(120))
                    .build())
            .build();

    public Model create(Agent agent, ModelPreset preset) {
        return create(agent, preset, false);
    }

    /**
     * multiAgent=true 时改用各协议扩展的 MultiAgentFormatter：
     * 历史里携带名称的用户/成员消息会被合并成带署名的 &lt;history&gt; 用户消息，
     * 群聊成员因此能分清「谁说了什么」，而不是把别人的发言当成自己的历史。
     */
    public Model create(Agent agent, ModelPreset preset, boolean multiAgent) {
        GenerateOptions.Builder options = GenerateOptions.builder();
        if (agent.getTemperature() != null) {
            options.temperature(agent.getTemperature());
        }
        String protocol = preset.getProtocol();
        return switch (protocol == null ? "" : protocol) {
            case ModelPresetService.PROTOCOL_ANTHROPIC_CHAT -> AnthropicChatModel.builder()
                    .apiKey(preset.getApiKey())
                    .baseUrl(preset.getBaseUrl())
                    .modelName(preset.getName())
                    .stream(true)
                    .defaultOptions(options.build())
                    .formatter(multiAgent ? new AnthropicMultiAgentFormatter() : new AnthropicChatFormatter())
                    .build();
            case ModelPresetService.PROTOCOL_GEMINI_CHAT -> GeminiChatModel.builder()
                    .apiKey(preset.getApiKey())
                    .baseUrl(preset.getBaseUrl())
                    .modelName(preset.getName())
                    .streamEnabled(true)
                    .defaultOptions(options.build())
                    .formatter(multiAgent ? new GeminiMultiAgentFormatter() : new GeminiChatFormatter())
                    .build();
            default -> {
                // 部分供应商默认不返回思考内容（reasoning_content），需显式 reasoning_effort 开启；
                // 空值不发送以兼容其他供应商。reasoning_effort 是 OpenAI 规范参数，其余格式不发送
                if (preset.getReasoningEffort() != null && !preset.getReasoningEffort().isBlank()) {
                    options.reasoningEffort(preset.getReasoningEffort().trim());
                }
                yield OpenAIChatModel.builder()
                        .apiKey(preset.getApiKey())
                        .baseUrl(preset.getBaseUrl())
                        .modelName(preset.getName())
                        .stream(true)
                        // 结构化输出强制走框架的合成工具路径：OpenAI 扩展不配置时默认 nativeStructuredOutput=true，
                        // 无工具结构化调用（自动生成、群聊裁决等）会发 response_format=json_schema(strict)，
                        // 部分兼容供应商不理会该参数、照常回普通文本，框架解析失败按原样返回且不抛异常，
                        // 「原生失败→合成工具兜底」永不触发，接口只能报「模型未返回有效结果」。
                        // 合成工具路径与会话主链路的工具调用同一机制，对所有供应商都稳定
                        .nativeStructuredOutput(false)
                        .formatter(multiAgent ? new OpenAIMultiAgentFormatter() : new OpenAIChatFormatter())
                        .generateOptions(options.build())
                        .httpTransport(MODEL_TRANSPORT)
                        .build();
            }
        };
    }
}
