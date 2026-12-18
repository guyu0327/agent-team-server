package com.guyu.agentteam.service.orchestration;

import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.service.ModelPresetService;
import com.guyu.agentteam.service.OutboundProxyService;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.JdkHttpTransport;
import io.agentscope.core.model.transport.ProxyConfig;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用智能体关联的模型预设按协议格式（OpenAI 兼容 / Anthropic / Gemini）构建 AgentScope 对话模型。
 * 统一「推理强度」五档（low/medium/high/xhigh/max）按模型家族适配为各协议变体：
 * OpenAI 格式 reasoning_effort 原样透传（严格供应商与未知模型超高/极限向下夹紧）；
 * Anthropic 新代走 adaptive thinking + output_config.effort，旧代走 budget_tokens 预算，
 * 3.5 及更早与未知模型不发；
 * Gemini 2.5 走 thinkingBudget 预算，3/4 代走 thinkingLevel 档位，2.0 及更早与未知模型不发。
 * 档位支持集优先查模型能力目录（ModelCatalog，models.dev 第一方快照），未收录回落正则分代推导；
 * 未知模型一律保守不发（CLI 引擎 5 家里 4 家的兜底共识），由预设「测试连接」实测兜底。
 * 目录同时适配温度与输出上限：官方标不接受温度的模型不下发用户温度；
 * 官方最大输出抬升框架默认 4096（常截断长回复），思考分支与抬升值取小。
 */
@Component
public class AgentModelFactory {

    /** 统一档位全集（低→高有序） */
    private static final List<String> EFFORT_ORDER = List.of("low", "medium", "high", "xhigh", "max");

    /** 五档全集的 Set 形态（正则分代推导路径的完整支持集） */
    private static final Set<String> FIVE_EFFORTS = Set.of("low", "medium", "high", "xhigh", "max");

    /** Anthropic 旧代预算梯子：max 档受「budget < max_tokens ≤ 输出帽(约 64k)」约束，封顶 49152（49152+8192=57344 < 64k） */
    private static Integer anthropicBudget(String effort) {
        return switch (effort) {
            case "low" -> 4096;
            case "medium" -> 8192;
            case "high" -> 16384;
            case "xhigh" -> 32768;
            case "max" -> 49152;
            default -> null;
        };
    }

    /** Gemini 2.5 预算梯子：2.5-flash 上限 24576、2.5-pro 上限 32768（下限 128/512 均低于梯子最小值） */
    private static Integer geminiBudget(String effort, boolean pro) {
        return switch (effort) {
            case "low" -> 4096;
            case "medium" -> 8192;
            case "high" -> 16384;
            case "xhigh" -> 24576;
            case "max" -> pro ? 32768 : 24576;
            default -> null;
        };
    }

    /** 输出上限抬升帽：官方标注存在稀奇大值（384k/1M 输出等），直接透传易撞严格网关的硬校验，统一封顶 */
    private static final int MAX_TOKENS_RAISE_CAP = 131072;

    /**
     * 思考分支的 max_tokens 合成：思考预算 + 8k 答案余量为基准，与目录官方最大输出取小；
     * 目录数据矛盾（官方输出上限低于预算余量）时保底不低于「预算 + 1k」，
     * 防止违反 max_tokens &gt; 思考预算的官方硬约束。
     */
    private static int maxTokensForThinking(int thinkingTokens, Integer raise) {
        int base = thinkingTokens + 8192;
        if (raise == null) {
            return base;
        }
        return Math.max(thinkingTokens + 1024, Math.min(base, raise));
    }

    /** 通用向下夹紧：档位不在允许集内时取「不高于所选档的最高允许档」（Claude Code 规则） */
    private static String clampEffort(String effort, Set<String> allowed) {
        int idx = EFFORT_ORDER.indexOf(effort);
        for (int i = idx; i >= 0; i--) {
            String candidate = EFFORT_ORDER.get(i);
            if (allowed.contains(candidate)) {
                return candidate;
            }
        }
        return EFFORT_ORDER.get(0);
    }

    /**
     * OpenAI 格式档位夹紧：宽容供应商（DashScope/DeepSeek 系，官方映射表消化超集档位、未知参数不报错）原样透传；
     * 目录命中时按官方档位集夹紧（models.dev 第一方数据，覆盖正则未知的新模型）；
     * 无目录时按家族推导：原生支持 xhigh 的家族（codex 系 / gpt-5.2）xhigh 原样、max 夹到 xhigh；
     * 其余（官方 OpenAI 严格校验 + 未知模型保守）xhigh/max 夹紧到 high——low/medium/high 在所有推理模型上都原生合法。
     */
    private static String clampOpenAiEffort(String effort, String modelName) {
        if (!EFFORT_ORDER.contains(effort)) {
            return ""; // 非法档位不发送（上游校验应已拦，防御性兜底）
        }
        String m = modelName.toLowerCase(Locale.ROOT);
        boolean tolerant = isTolerantFamily(m);
        if (!tolerant) {
            ModelCatalog.Entry c = ModelCatalog.lookup(modelName);
            if (c != null && c.hasEfforts()) {
                return clampEffort(effort, Set.copyOf(c.efforts()));
            }
        }
        boolean xhighNative = m.contains("codex") || m.startsWith("gpt-5.2");
        return switch (effort) {
            case "xhigh" -> tolerant || xhighNative ? "xhigh" : "high";
            case "max" -> tolerant ? "max" : xhighNative ? "xhigh" : "high";
            default -> effort;
        };
    }

    /** 宽容供应商家族：官方映射表消化超集档位、未知参数不报错，档位原样透传不做客户端夹紧；
     *  网关前缀命名（workbuddy/deepseek-flash 等）剥掉首段前缀后同样认家族 */
    private static boolean isTolerantFamily(String lowerModelName) {
        String m = lowerModelName.toLowerCase(Locale.ROOT);
        if (m.startsWith("deepseek") || m.startsWith("qwen") || m.startsWith("minimax") || m.startsWith("glm")) {
            return true;
        }
        int slash = m.indexOf('/');
        if (slash >= 0) {
            String tail = m.substring(slash + 1);
            return tail.startsWith("deepseek") || tail.startsWith("qwen")
                    || tail.startsWith("minimax") || tail.startsWith("glm");
        }
        return false;
    }

    // ===== Anthropic 分代判定 =====
    // 两代官方命名都要认：新命名 family-first（claude-opus-4-8 / claude-sonnet-4-5-20250929），
    // 旧命名 version-first（claude-3-7-sonnet-20250219）；先查 version-first，防止 family-first 误吞旧名尾缀日期
    private static final Pattern CLAUDE_VERSION_FIRST =
            Pattern.compile("claude[-._](\\d{1,2})[-._](\\d{1,2})[-._](opus|sonnet|haiku)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLAUDE_FAMILY_FIRST =
            Pattern.compile("(?:claude-)?(opus|sonnet|haiku|fable|mythos)[-._](\\d{1,2})(?:[-._](\\d{1,2}))?", Pattern.CASE_INSENSITIVE);

    private enum ThinkingMode { NONE, BUDGET, LEVEL, ADAPTIVE }

    /** 分代解析结果：BUDGET 带 budget、LEVEL 带 level（Gemini 3/4 档位）、ADAPTIVE 带 level（Anthropic 新代档位） */
    private record Thinking(ThinkingMode mode, Integer budget, String level) {
        static final Thinking NONE = new Thinking(ThinkingMode.NONE, null, null);
    }

    private static Thinking budgetOf(Integer budget) {
        return budget == null ? Thinking.NONE : new Thinking(ThinkingMode.BUDGET, budget, null);
    }

    /** Anthropic 新代 adaptive：level 已按支持集夹紧（目录官方档位集或正则分代推导集） */
    private static Thinking adaptiveOf(String effort, Set<String> allowed) {
        if (effort.isEmpty()) {
            return new Thinking(ThinkingMode.ADAPTIVE, null, null); // 默认档：不发思考参数，但温度钳制仍生效
        }
        return new Thinking(ThinkingMode.ADAPTIVE, null, clampEffort(effort, allowed));
    }

    private static Thinking resolveAnthropicThinking(String modelName, String effort) {
        // 目录优先：models.dev 第一方条目（含官方已向 4.5/4.6 老代开放 effort 的更新数据）
        ModelCatalog.Entry c = ModelCatalog.lookup(modelName);
        if (c != null) {
            if (!c.reasoning()) {
                return Thinking.NONE; // 目录确认非推理模型
            }
            if (c.hasEfforts()) {
                return adaptiveOf(effort, Set.copyOf(c.efforts()));
            }
            // 有记录但无档位 knob（仅 toggle / 无 max 预算）：回落正则分代
        }
        Matcher vm = CLAUDE_VERSION_FIRST.matcher(modelName);
        if (vm.find()) {
            // 旧命名：3.7 起支持 extended thinking，3.5 及更早不支持
            boolean is37 = "3".equals(vm.group(1)) && "7".equals(vm.group(2));
            return is37 ? budgetOf(anthropicBudget(effort)) : Thinking.NONE;
        }
        Matcher fm = CLAUDE_FAMILY_FIRST.matcher(modelName);
        if (fm.find()) {
            String family = fm.group(1).toLowerCase(Locale.ROOT);
            int major = Integer.parseInt(fm.group(2));
            int minor = fm.group(3) == null ? 0 : Integer.parseInt(fm.group(3));
            if (family.equals("fable") || family.equals("mythos")) {
                return adaptiveOf(effort, FIVE_EFFORTS);
            }
            if (major >= 5) {
                return adaptiveOf(effort, FIVE_EFFORTS);
            }
            if (major == 4) {
                if (minor >= 7) {
                    return adaptiveOf(effort, FIVE_EFFORTS);
                }
                if (minor == 6) {
                    return adaptiveOf(effort, Set.of("low", "medium", "high", "max")); // 4.6 代无 xhigh
                }
                return budgetOf(anthropicBudget(effort)); // 4.0–4.5 旧代预算
            }
            if (major == 3 && minor >= 7) {
                return budgetOf(anthropicBudget(effort));
            }
            return Thinking.NONE;
        }
        return Thinking.NONE; // 未知模型（代理自命名等）：保守不发，测试连接实测兜底
    }

    // ===== Gemini 分代判定 =====
    private static final Pattern GEMINI_GEN =
            Pattern.compile("^gemini-(\\d)(?:[.-](\\d{1,2}))?", Pattern.CASE_INSENSITIVE);
    /** 原生支持 xhigh 档的 Gemini 4 系（官方档位表：4-neon/4-hydrogen） */
    private static final Pattern GEMINI_XHIGH =
            Pattern.compile("^gemini-4-(neon|hydrogen)", Pattern.CASE_INSENSITIVE);

    /** Gemini 基础预算梯子（不含家族帽）：目录给出官方区间时取值后夹进区间 */
    private static Integer baseGeminiBudget(String effort) {
        return switch (effort) {
            case "low" -> 4096;
            case "medium" -> 8192;
            case "high" -> 16384;
            case "xhigh" -> 24576;
            case "max" -> 32768;
            default -> null;
        };
    }

    private static Thinking resolveGeminiThinking(String modelName, String effort) {
        // 目录优先：官方档位集走 thinkingLevel，官方预算区间走 thinkingBudget 夹紧
        ModelCatalog.Entry c = ModelCatalog.lookup(modelName);
        if (c != null) {
            if (!c.reasoning()) {
                return Thinking.NONE;
            }
            if (c.hasEfforts()) {
                if (effort.isEmpty()) {
                    return Thinking.NONE;
                }
                return new Thinking(ThinkingMode.LEVEL, null, clampEffort(effort, Set.copyOf(c.efforts())));
            }
            if (c.budget() != null) {
                Integer base = baseGeminiBudget(effort);
                if (base == null) {
                    return Thinking.NONE;
                }
                int clamped = Math.max(c.budget()[0], Math.min(c.budget()[1], base));
                return budgetOf(clamped);
            }
            // 有记录但无档位 knob：回落正则分代
        }
        Matcher m = GEMINI_GEN.matcher(modelName);
        if (!m.find()) {
            return Thinking.NONE; // 非 gemini 命名（自定义代理模型）：保守不发
        }
        int gen = Integer.parseInt(m.group(1));
        if (gen >= 3) {
            if (effort.isEmpty()) {
                return Thinking.NONE;
            }
            boolean xhighNative = GEMINI_XHIGH.matcher(modelName).find();
            Set<String> allowed;
            if (xhighNative) {
                allowed = Set.of("low", "medium", "high", "xhigh");
            } else if (gen == 3 && "1".equals(m.group(2)) && modelName.toLowerCase(Locale.ROOT).contains("pro")) {
                allowed = Set.of("low", "high"); // 3.1-pro 官方档位表只有两档
            } else {
                allowed = Set.of("low", "medium", "high");
            }
            return new Thinking(ThinkingMode.LEVEL, null, clampEffort(effort, allowed));
        }
        if (gen == 2 && "5".equals(m.group(2))) {
            boolean pro = modelName.toLowerCase(Locale.ROOT).contains("pro");
            return budgetOf(geminiBudget(effort, pro));
        }
        return Thinking.NONE; // 2.0 及更早不支持 thinkingConfig
    }

    /**
     * 框架传输层默认 readTimeout/responseTimeout 均仅 5 分钟，会把单次流式模型调用
     * （长输出/慢供应商）在 300 秒掐断，与协作成员轮上限（120 分钟）不匹配。
     * 两项放开到同量级作为保险（此前 300 秒中止的主因是工具执行层的 TOOL_DEFAULTS，
     * 在各 ReActAgent 构建处以 toolExecutionConfig 放开）；流中途静默仍按框架
     * 默认 5 分钟判死（真死连接不该久等）。
     * 仅作用于 OpenAI 扩展（JdkHttpTransport）；Anthropic/Gemini 扩展走官方 SDK
     * 自带客户端，超时由 SDK 默认值控制，此处不接管。
     * 出站自动跟随系统代理：OpenAI 传输层携带检测到的系统代理 ProxyConfig（框架原生支持），
     * 按当前检测值缓存——系统代理开关/换端口后下一轮自动重建生效。
     */
    private static volatile String cachedProxyKey = null;
    private static volatile HttpTransport cachedTransport = null;

    /** 取共享传输层：按「当前系统代理检测值」为键缓存，检测值变化（开关/换端口）时重建 */
    private static HttpTransport transportFor() {
        ProxyConfig proxy = OutboundProxyService.modelProxyConfig();
        String key = proxy == null ? "" : proxy.getHost() + ":" + proxy.getPort();
        HttpTransport t = cachedTransport;
        if (t == null || !key.equals(cachedProxyKey)) {
            t = buildTransport(proxy);
            cachedTransport = t;
            cachedProxyKey = key;
        }
        return t;
    }

    private static HttpTransport buildTransport(ProxyConfig proxy) {
        HttpTransportConfig.Builder cb = HttpTransportConfig.builder()
                .responseTimeout(Duration.ofMinutes(120))
                .readTimeout(Duration.ofMinutes(120));
        if (proxy != null) {
            cb.proxy(proxy);
        }
        return JdkHttpTransport.builder().config(cb.build()).build();
    }

    public Model create(Agent agent, ModelPreset preset) {
        return build(agent, preset, false, null, null, true);
    }

    public Model create(Agent agent, ModelPreset preset, boolean multiAgent) {
        return build(agent, preset, multiAgent, null, null, true);
    }

    /**
     * multiAgent=true 时改用各协议扩展的 MultiAgentFormatter：
     * 历史里携带名称的用户/成员消息会被合并成带署名的 &lt;history&gt; 用户消息，
     * 群聊成员因此能分清「谁说了什么」，而不是把别人的发言当成自己的历史。
     * modelNameOverride 为会话级点选的模型 ID（消息页切换）：须在预设模型列表内才生效，
     * 否则（null/空白/已不在列表）按预设默认模型处理，回落语义与 default_model 一致。
     */
    public Model create(Agent agent, ModelPreset preset, boolean multiAgent, String modelNameOverride) {
        return build(agent, preset, multiAgent, modelNameOverride, null, true);
    }

    public Model create(Agent agent, ModelPreset preset, boolean multiAgent,
                        String modelNameOverride, String effortOverride) {
        return build(agent, preset, multiAgent, modelNameOverride, effortOverride, true);
    }

    /**
     * 后台工具调用（会话标题生成 / 上下文压缩 / 智能体信息自动填充）：无论预设设了什么档位，
     * 一律不携带推理强度参数——省 token 与时延（参照 CLI 引擎内部辅助调用关思考的做法）。
     */
    public Model createUtilityModel(Agent agent, ModelPreset preset) {
        return build(agent, preset, false, null, null, false);
    }

    /** 推理强度档位解析：会话级点选优先（仅认五档，其余值视为未指定），未指定回落预设档位 */
    private static String resolveEffort(String presetEffort, String effortOverride) {
        String o = effortOverride == null ? "" : effortOverride.trim();
        if (EFFORT_ORDER.contains(o)) {
            return o;
        }
        return presetEffort == null ? "" : presetEffort.trim();
    }

    private Model build(Agent agent, ModelPreset preset, boolean multiAgent,
                        String modelNameOverride, String effortOverride, boolean withEffort) {
        GenerateOptions.Builder options = GenerateOptions.builder();
        String protocol = preset.getProtocol();
        ProxyConfig proxy = OutboundProxyService.modelProxyConfig();
        // 默认调用模型由用户点选（不按列表位置约定）；未指定时回落列表第一个，列表为空回落 name（旧数据兜底）；
        // 会话级点选覆盖优先（须仍在预设列表内）
        String override = modelNameOverride == null ? "" : modelNameOverride.trim();
        String modelName = override.isEmpty() || !preset.modelList().contains(override)
                ? preset.resolveDefaultModel()
                : override;
        // 目录命中后按官方标注适配两项出线参数（未收录模型维持原行为，两个适配都不发）：
        // 温度——官方标 false（不接受）的模型不下发用户温度（硬约束，发了即 400/被忽略），true/未知按用户设置；
        // 输出上限——官方最大输出抬升框架默认 4096（常截断长回复/工具重输出），封顶抬升帽防稀奇大值撞严格网关
        ModelCatalog.Entry cat = ModelCatalog.lookup(modelName);
        if (agent.getTemperature() != null) {
            Boolean tempAccepted = cat == null ? null : cat.temperature();
            if (tempAccepted == null || tempAccepted) {
                options.temperature(agent.getTemperature());
            }
        }
        Integer outRaise = cat != null && cat.output() != null
                ? (int) Math.min(cat.output(), MAX_TOKENS_RAISE_CAP)
                : null;
        // 统一「推理强度」五档：会话级点选覆盖优先，未点选按预设档位；后台工具调用（withEffort=false）一律不带
        String effort = withEffort ? resolveEffort(preset.getReasoningEffort(), effortOverride) : "";
        return switch (protocol == null ? "" : protocol) {
            case ModelPresetService.PROTOCOL_ANTHROPIC_CHAT -> {
                // 按模型代际适配：新代 adaptive + output_config.effort（additionalBodyParams 透传，formatter 只消费
                // temperature/topP/topK/maxTokens/additionalBodyParams，字节码已核）；旧代 budget_tokens
                Thinking t = resolveAnthropicThinking(modelName, effort);
                switch (t.mode()) {
                    case BUDGET -> {
                        // 官方约束：开思考时 temperature 只能为 1（无论用户给智能体设了什么温度）
                        options.temperature(1.0);
                        // max_tokens 必须大于思考预算（否则官方 API 直接报错），并与目录抬升值取小
                        options.maxTokens(maxTokensForThinking(t.budget(), outRaise));
                        options.additionalBodyParam("thinking", Map.of("type", "enabled", "budget_tokens", t.budget()));
                    }
                    case ADAPTIVE -> {
                        // 新代模型对非默认 temperature/top_p/top_k 一律 400（无论是否开思考），命中新代即钳到 1
                        options.temperature(1.0);
                        if (t.level() != null) {
                            // adaptive 的思考 token 计入 max_tokens，按档位给足余量（梯子复用预算表），与目录抬升值取小
                            options.maxTokens(maxTokensForThinking(anthropicBudget(t.level()), outRaise));
                            options.additionalBodyParam("thinking", Map.of("type", "adaptive"));
                            options.additionalBodyParam("output_config", Map.of("effort", t.level()));
                        } else if (outRaise != null) {
                            // 默认档不发思考参数，仅抬输出上限
                            options.maxTokens(outRaise);
                        }
                    }
                    default -> {
                        // NONE：旧模型/未知模型不发思考参数；目录给官方最大输出时抬升框架默认 4096
                        if (outRaise != null) {
                            options.maxTokens(outRaise);
                        }
                    }
                }
                // Anthropic 走官方 OkHttp 客户端：扩展构造器把 ProxyConfig.toJavaProxy() 交给客户端（字节码已核）
                AnthropicChatModel.Builder ab = AnthropicChatModel.builder()
                        .apiKey(preset.getApiKey())
                        .baseUrl(preset.getBaseUrl())
                        .modelName(modelName)
                        .stream(true)
                        .defaultOptions(options.build())
                        .formatter(multiAgent ? new AnthropicMultiAgentFormatter() : new AnthropicChatFormatter());
                if (proxy != null) {
                    ab.proxy(proxy);
                }
                yield ab.build();
            }
            case ModelPresetService.PROTOCOL_GEMINI_CHAT -> {
                // 按模型代际适配：2.5 代 thinkingBudget 预算；3/4 代 thinkingLevel 档位（框架不消费，formatter 子类注入）
                Thinking g = resolveGeminiThinking(modelName, effort);
                Object formatter;
                switch (g.mode()) {
                    case BUDGET -> {
                        // formatter 非空预算即自动带 includeThoughts(true)（chat 与 multiagent 同路径，字节码已核）
                        options.thinkingBudget(g.budget());
                        formatter = multiAgent ? new GeminiMultiAgentFormatter() : new GeminiChatFormatter();
                    }
                    case LEVEL -> {
                        formatter = multiAgent
                                ? new GeminiLevelMultiAgentFormatter(g.level())
                                : new GeminiLevelChatFormatter(g.level());
                    }
                    default -> {
                        formatter = multiAgent ? new GeminiMultiAgentFormatter() : new GeminiChatFormatter();
                    }
                }
                // 目录给官方最大输出时抬升框架默认 4096（思考 token 计入输出上限，官方预算/档位组合本身兼容）
                if (outRaise != null) {
                    options.maxTokens(outRaise);
                }
                // Gemini 走 google-genai 官方客户端：扩展把 ProxyConfig 转为原生 ClientOptions.proxyOptions（字节码已核）
                GeminiChatModel.Builder gb = GeminiChatModel.builder()
                        .apiKey(preset.getApiKey())
                        .baseUrl(preset.getBaseUrl())
                        .modelName(modelName)
                        .streamEnabled(true)
                        .defaultOptions(options.build())
                        .formatter((io.agentscope.core.formatter.Formatter<com.google.genai.types.Content,
                                com.google.genai.types.GenerateContentResponse,
                                com.google.genai.types.GenerateContentConfig.Builder>) formatter);
                if (proxy != null) {
                    gb.proxy(proxy);
                }
                yield gb.build();
            }
            default -> {
                // reasoning_effort 是 OpenAI 规范参数，按模型家族夹紧后原样发送；空值不发送以兼容其余供应商；
                // 目录确认非推理的模型（gpt-4o 等）整个不发，而不是夹紧后硬发
                if (!effort.isEmpty()) {
                    ModelCatalog.Entry c = ModelCatalog.lookup(modelName);
                    boolean knownNonReasoning = c != null && !c.reasoning();
                    String clamped = knownNonReasoning ? "" : clampOpenAiEffort(effort, modelName);
                    if (!clamped.isEmpty()) {
                        options.reasoningEffort(clamped);
                    }
                }
                // 目录给官方最大输出时抬升框架默认 4096（未收录模型维持框架默认）
                if (outRaise != null) {
                    options.maxTokens(outRaise);
                }
                OpenAIChatModel.Builder ob = OpenAIChatModel.builder()
                        .apiKey(preset.getApiKey())
                        .baseUrl(preset.getBaseUrl())
                        .modelName(modelName)
                        .stream(true)
                        // 结构化输出强制走框架的合成工具路径：OpenAI 扩展不配置时默认 nativeStructuredOutput=true，
                        // 无工具结构化调用（自动生成、群聊裁决等）会发 response_format=json_schema(strict)，
                        // 部分兼容供应商不理会该参数、照常回普通文本，框架解析失败按原样返回且不抛异常，
                        // 「原生失败→合成工具兜底」永不触发，接口只能报「模型未返回有效结果」。
                        // 合成工具路径与会话主链路的工具调用同一机制，对所有供应商都稳定
                        .nativeStructuredOutput(false)
                        .formatter(multiAgent ? new OpenAIMultiAgentFormatter() : new OpenAIChatFormatter())
                        .generateOptions(options.build())
                        .httpTransport(transportFor());
                yield ob.build();
            }
        };
    }

    // ===== 会话级能力查询（切换器灰显/悬浮提示用） =====

    /**
     * 模型推理能力查询结果：recognized=模型是否可识别（目录命中或正则分代命中）；
     * reasoning=是否推理模型；levels=原生支持的统一档位子集（空集+recognized 表示不支持推理档位，
     * 空集+未识别表示未知模型）。宽容供应商家族一律返回五档全集（档位透传，供应商自行映射）。
     */
    public record EffortCapability(boolean recognized, boolean reasoning, List<String> levels) {
    }

    /**
     * 查询模型在指定协议下的推理能力（与 build() 的实际出线行为同源）：
     * 目录命中时给官方档位集/非推理判定，未命中回落正则分代推导，
     * 两路都未识别按未知模型处理（anthropic/gemini 保守不发，openai 兼容按家族夹紧发送）。
     */
    public static EffortCapability effortCapability(String protocol, String modelName) {
        String p = protocol == null ? "" : protocol;
        boolean anthropic = ModelPresetService.PROTOCOL_ANTHROPIC_CHAT.equals(p);
        boolean gemini = ModelPresetService.PROTOCOL_GEMINI_CHAT.equals(p);
        String name = modelName == null ? "" : modelName.trim();
        ModelCatalog.Entry c = ModelCatalog.lookup(name);
        if (c == null) {
            // 目录未收录：正则推导命中与否决定可识别性（与出线路径一致）
            boolean recognized;
            if (anthropic) {
                recognized = CLAUDE_VERSION_FIRST.matcher(name).find() || CLAUDE_FAMILY_FIRST.matcher(name).find();
            } else if (gemini) {
                recognized = GEMINI_GEN.matcher(name).find();
            } else {
                // openai 兼容：宽容家族档位原样透传（与 clampOpenAiEffort 同源），五档不灰显；
                // 其余未知模型视为可识别、档位整列降弱（服务端仍按家族夹紧兜底）
                return new EffortCapability(!name.isEmpty(), true,
                        isTolerantFamily(name) ? EFFORT_ORDER : List.of());
            }
            return new EffortCapability(recognized, true, List.of());
        }
        if (!c.reasoning()) {
            return new EffortCapability(true, false, List.of());
        }
        if (c.hasEfforts()) {
            if (!anthropic && !gemini && isTolerantFamily(name)) {
                return new EffortCapability(true, true, EFFORT_ORDER); // 宽容家族档位透传，不灰显
            }
            return new EffortCapability(true, true, c.efforts());
        }
        if (c.budget() != null && gemini) {
            return new EffortCapability(true, true, EFFORT_ORDER); // 预算型：各档位夹进官方区间，不灰显
        }
        // 有记录但无档位 knob：目录给不出档位落点，与未知模型同等对待
        return new EffortCapability(false, true, List.of());
    }
}
