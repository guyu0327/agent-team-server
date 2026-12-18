package com.guyu.agentteam.service;

import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.common.Str;
import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.Ids;
import com.guyu.agentteam.dto.ModelListRequest;
import com.guyu.agentteam.dto.ModelListResult;
import com.guyu.agentteam.dto.ModelEffortCapabilityDto;
import com.guyu.agentteam.dto.ModelPresetDto;
import com.guyu.agentteam.dto.ModelPresetTestRequest;
import com.guyu.agentteam.dto.ModelPresetTestResult;
import com.guyu.agentteam.dto.ModelPresetUpsertRequest;
import com.guyu.agentteam.dto.PresetApplyAgentsRequest;
import com.guyu.agentteam.dto.PresetApplyResult;
import com.guyu.agentteam.entity.Agent;
import com.guyu.agentteam.entity.AppLog;
import com.guyu.agentteam.entity.ModelPreset;
import com.guyu.agentteam.repository.AgentRepository;
import com.guyu.agentteam.repository.ModelPresetRepository;
import com.guyu.agentteam.service.orchestration.AgentModelFactory;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ModelPresetService {

    private static final Logger LOG = LoggerFactory.getLogger(ModelPresetService.class);

    /** 协议类型常量：对话（OpenAI 兼容 / Anthropic / Gemini）/ DashScope / OpenAI Images / 硅基流动 文生图 */
    public static final String PROTOCOL_CHAT = "openai-chat";
    public static final String PROTOCOL_ANTHROPIC_CHAT = "anthropic-chat";
    public static final String PROTOCOL_GEMINI_CHAT = "gemini-chat";
    public static final String PROTOCOL_DASHSCOPE_IMAGE = "dashscope-image";
    public static final String PROTOCOL_OPENAI_IMAGE = "openai-image";
    public static final String PROTOCOL_SILICONFLOW_IMAGE = "siliconflow-image";

    public static final List<String> SUPPORTED_PROTOCOLS =
            List.of(PROTOCOL_CHAT, PROTOCOL_ANTHROPIC_CHAT, PROTOCOL_GEMINI_CHAT,
                    PROTOCOL_DASHSCOPE_IMAGE, PROTOCOL_OPENAI_IMAGE, PROTOCOL_SILICONFLOW_IMAGE);

    /** 是否对话类协议（三种对话格式通用；文生图协议返回 false） */
    public static boolean isChatProtocol(String protocol) {
        return PROTOCOL_CHAT.equals(protocol) || PROTOCOL_ANTHROPIC_CHAT.equals(protocol)
                || PROTOCOL_GEMINI_CHAT.equals(protocol);
    }

    /** reasoning_effort 合法取值（OpenAI 规范）；空串表示不发送该参数 */
    public static final List<String> SUPPORTED_REASONING_EFFORTS = List.of("low", "medium", "high", "xhigh", "max");

    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int TEST_REPLY_MAX = 200;

    /** 拉模型列表用的独立 HTTP 客户端：出站跟随系统代理（海外供应商需要），单请求 30 秒超时 */
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(30);
    private static final HttpClient FETCH_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .proxy(OutboundProxyService.selector())
            .build();
    /** Anthropic 官方要求的版本头 */
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    /** baseUrl 路径里的版本段（/v1、/v3、/v4 等），用于推导模型列表地址 */
    private static final Pattern VERSION_IN_PATH = Pattern.compile("/v\\d+");
    private static final int SNIPPET_MAX = 200;

    private final ModelPresetRepository presets;
    private final AgentRepository agents;
    private final AgentModelFactory modelFactory;
    private final AppLogService appLogs;
    private final BuiltinAgentService builtinAgents;

    public ModelPresetService(ModelPresetRepository presets, AgentRepository agents,
                              AgentModelFactory modelFactory, AppLogService appLogs,
                              BuiltinAgentService builtinAgents) {
        this.presets = presets;
        this.agents = agents;
        this.modelFactory = modelFactory;
        this.appLogs = appLogs;
        this.builtinAgents = builtinAgents;
    }

    @Transactional(readOnly = true)
    public List<ModelPresetDto> list() {
        return presets.findByOrderByCreatedAtAsc().stream().map(ModelPresetDto::from).toList();
    }

    @Transactional
    public ModelPresetDto create(ModelPresetUpsertRequest req) {
        validate(req);
        long now = System.currentTimeMillis();
        ModelPreset p = new ModelPreset();
        p.setId(Ids.next());
        apply(p, req, true);
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        presets.save(p);
        return ModelPresetDto.from(p);
    }

    @Transactional
    public ModelPresetDto update(String id, ModelPresetUpsertRequest req) {
        validate(req);
        ModelPreset p = find(id);
        apply(p, req, false);
        p.setUpdatedAt(System.currentTimeMillis());
        presets.save(p);
        return ModelPresetDto.from(p);
    }

    @Transactional
    public void delete(String id) {
        long used = agents.countByPresetId(id);
        long usedAsImage = agents.countByImagePresetId(id);
        if (used > 0 || usedAsImage > 0) {
            throw ApiException.badRequest("该预设正被 " + (used + usedAsImage) + " 个智能体使用，无法删除");
        }
        // 内置智能体（审批官/回复审查器/会话压缩器/群聊编排器）pin 了该模型则顺带清除，角色回落自动选择
        builtinAgents.clearPresetRefs(id);
        presets.delete(find(id));
    }

    /**
     * 用表单当前值（可未保存）发一条真实消息验证连通性，仅支持对话预设；
     * apiKey 留空且 presetId 非空时回落到库内已存密钥（编辑态「保持不变」场景）。
     */
    public ModelPresetTestResult test(ModelPresetTestRequest req) {
        if (req == null || req.baseUrl() == null || req.baseUrl().isBlank()) {
            throw ApiException.badRequest("请先填写 API 地址");
        }
        String protocol = Str.isBlank(req.protocol()) ? PROTOCOL_CHAT : req.protocol().trim();
        if (!isChatProtocol(protocol)) {
            throw ApiException.badRequest("该预设类型暂不支持测试连接");
        }
        String apiKey = req.apiKey() == null ? "" : req.apiKey().trim();
        // 要测试的模型：请求里带的优先（前端传点选的默认模型），否则回落库内默认模型；顺带补库内密钥
        String model = req.model() == null ? "" : req.model().trim();
        if ((model.isEmpty() || apiKey.isEmpty()) && !Str.isBlank(req.presetId())) {
            ModelPreset stored = presets.findById(req.presetId().trim()).orElse(null);
            if (stored != null) {
                if (model.isEmpty()) {
                    model = stored.resolveDefaultModel();
                }
                if (apiKey.isEmpty() && stored.getApiKey() != null) {
                    apiKey = stored.getApiKey();
                }
            }
        }
        if (model.isEmpty()) {
            throw ApiException.badRequest("请先填写 API 地址并保留至少一个模型");
        }
        String effort = normalizeEffort(req.reasoningEffort());
        ModelPreset probe = new ModelPreset();
        probe.setName(model);
        probe.setModelList(List.of(model));
        probe.setDefaultModel(model);
        probe.setProtocol(protocol);
        probe.setBaseUrl(req.baseUrl().trim());
        probe.setApiKey(apiKey);
        probe.setReasoningEffort(effort);
        long start = System.currentTimeMillis();
        try (ReActAgent tester = ReActAgent.builder()
                .name("preset-tester")
                .sysPrompt("你是模型连通性测试器。收到任何消息都只回复一个词：pong")
                .model(modelFactory.create(new Agent(), probe))
                .modelExecutionConfig(ConversationStreamSupport.modelCallExecutionConfig())
                .build()) {
            Msg out = tester.call(List.of(UserMessage.builder().textContent("ping").build())).block(TEST_TIMEOUT);
            long latency = System.currentTimeMillis() - start;
            String reply = out == null || out.getTextContent() == null ? "" : out.getTextContent().trim();
            if (reply.length() > TEST_REPLY_MAX) {
                reply = reply.substring(0, TEST_REPLY_MAX) + "…";
            }
            if (reply.isEmpty()) {
                return new ModelPresetTestResult(false, latency, "",
                        "模型已连通但未返回内容，请确认模型名称是否正确");
            }
            return new ModelPresetTestResult(true, latency, reply, "连接成功");
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            appLogs.record(AppLog.TYPE_API_ERROR, "", "",
                    "模型预设「" + model + "」测试连接失败：" + ConversationStreamSupport.errorDetail(e));
            return new ModelPresetTestResult(false, latency, "", "连接失败：" + rootMessage(e));
        }
    }

    /**
     * 模型推理能力查询（会话切换器灰显与悬浮提示用）：与模型构建同源的档位识别结果，
     * 目录优先（models.dev 第一方快照）、正则分代兜底；宽容供应商家族返回五档全集不灰显。
     */
    public ModelEffortCapabilityDto effortCapability(String id, String model) {
        ModelPreset preset = find(id);
        AgentModelFactory.EffortCapability cap = AgentModelFactory.effortCapability(preset.getProtocol(), model);
        return new ModelEffortCapabilityDto(cap.recognized(), cap.reasoning(), cap.levels());
    }

    /**
     * 拉取供应商模型列表（表单当前值，可未保存）：OpenAI 兼容 GET /models（Bearer）、
     * Anthropic GET /v1/models（x-api-key + 版本头）、Gemini GET /v1beta/models（x-goog-api-key，仅保留支持 generateContent 的）。
     * apiKey 留空且 presetId 非空时回落库内已存密钥；modelsUrl 非空时优先（内置供应商由前端显式给出）。
     */
    public ModelListResult fetchModels(ModelListRequest req) {
        if (req == null || req.baseUrl() == null || req.baseUrl().isBlank()) {
            throw ApiException.badRequest("请先填写 API 地址");
        }
        String protocol = Str.isBlank(req.protocol()) ? PROTOCOL_CHAT : req.protocol().trim();
        if (!SUPPORTED_PROTOCOLS.contains(protocol)) {
            throw ApiException.badRequest("不支持的预设类型：" + protocol);
        }
        String apiKey = req.apiKey() == null ? "" : req.apiKey().trim();
        if (apiKey.isEmpty() && !Str.isBlank(req.presetId())) {
            ModelPreset stored = presets.findById(req.presetId().trim()).orElse(null);
            if (stored != null && stored.getApiKey() != null) {
                apiKey = stored.getApiKey();
            }
        }
        String url = resolveModelsUrl(protocol, req.baseUrl(), req.modelsUrl());
        HttpResponse<String> response;
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url)).timeout(FETCH_TIMEOUT).GET();
            switch (protocol) {
                case PROTOCOL_ANTHROPIC_CHAT -> rb.header("x-api-key", apiKey).header("anthropic-version", ANTHROPIC_VERSION);
                case PROTOCOL_GEMINI_CHAT -> rb.header("x-goog-api-key", apiKey);
                default -> rb.header("Authorization", "Bearer " + apiKey);
            }
            response = FETCH_CLIENT.send(rb.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            LOG.info("拉取模型列表失败 url={} protocol={} err={}", url, protocol, ConversationStreamSupport.errorDetail(e));
            throw ApiException.badRequest("获取模型列表失败：" + rootMessage(e));
        }
        String body = response.body();
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            // 报错分层：用户消息带状态码与响应体摘要，完整响应体落运行日志
            LOG.info("拉取模型列表失败 url={} protocol={} status={} body={}", url, protocol, response.statusCode(), body);
            throw ApiException.badRequest("获取模型列表失败：HTTP " + response.statusCode() + " " + snippet(body));
        }
        List<String> models = parseModelIds(body, protocol);
        LOG.info("拉取模型列表成功 url={} protocol={} count={} ids={}", url, protocol, models.size(), models);
        return new ModelListResult(models);
    }

    /** 模型列表地址：显式 modelsUrl 优先（内置供应商传入），否则按协议从 baseUrl 推导 */
    private static String resolveModelsUrl(String protocol, String baseUrl, String modelsUrl) {
        String explicit = modelsUrl == null ? "" : modelsUrl.trim();
        if (!explicit.isEmpty()) {
            if (!explicit.startsWith("http://") && !explicit.startsWith("https://")) {
                throw ApiException.badRequest("模型列表地址需以 http(s):// 开头");
            }
            return explicit;
        }
        String base = baseUrl.trim().replaceAll("/+$", "");
        if (PROTOCOL_GEMINI_CHAT.equals(protocol)) {
            return base + "/v1beta/models";
        }
        // 找路径中最后一个 /vN 版本段（/v1、/v3、/v4），截断到该段后拼 /models；
        // 无版本段时补 /v1（Anthropic 惯例域名直达，/v1/models 恰为官方列表地址）
        Matcher m = VERSION_IN_PATH.matcher(base);
        int end = -1;
        while (m.find()) {
            end = m.end();
        }
        if (end > 0) {
            return base.substring(0, end) + "/models";
        }
        return base + "/v1/models";
    }

    /** 解析模型列表响应：Gemini 为 models[].name（剥 models/ 前缀、仅留支持 generateContent 的），其余为 data[].id；统一字母序 */
    private static List<String> parseModelIds(String body, String protocol) {
        JsonNode root = Json.mapper().readTree(body);
        List<String> out = new ArrayList<>();
        JsonNode arr = PROTOCOL_GEMINI_CHAT.equals(protocol) ? root.path("models") : root.path("data");
        if (!arr.isArray() || arr.isEmpty()) {
            throw new IllegalStateException("响应中没有模型列表数组：" + snippet(body));
        }
        for (JsonNode n : arr) {
            String id = PROTOCOL_GEMINI_CHAT.equals(protocol) ? n.path("name").asText("") : n.path("id").asText("");
            if (id.startsWith("models/")) {
                id = id.substring("models/".length());
            }
            if (id.isBlank()) {
                continue;
            }
            if (PROTOCOL_GEMINI_CHAT.equals(protocol)) {
                JsonNode methods = n.path("supportedGenerationMethods");
                if (methods.isArray() && !methods.isEmpty()) {
                    boolean usable = false;
                    for (JsonNode m : methods) {
                        if ("generateContent".equals(m.asText(""))) {
                            usable = true;
                            break;
                        }
                    }
                    if (!usable) {
                        continue;
                    }
                }
            }
            out.add(id);
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("响应中没有可用模型：" + snippet(body));
        }
        Collections.sort(out);
        return out;
    }

    private static String snippet(String body) {
        String text = body == null ? "" : body.trim();
        return text.length() > SNIPPET_MAX ? text.substring(0, SNIPPET_MAX) + "…" : text;
    }

    /** 批量应用到智能体：对话预设写 presetId，文生图预设写 imagePresetId；任一智能体不存在则整体不生效 */
    @Transactional
    public PresetApplyResult applyToAgents(String presetId, PresetApplyAgentsRequest req) {
        ModelPreset p = find(presetId);
        if (req == null || req.agentIds() == null || req.agentIds().isEmpty()) {
            throw ApiException.badRequest("请选择要应用的智能体");
        }
        boolean chat = isChatProtocol(p.getProtocol());
        List<Agent> targets = req.agentIds().stream()
                .map(id -> id == null ? "" : id.trim())
                .filter(id -> !id.isEmpty())
                .distinct()
                .map(id -> agents.findById(id).orElseThrow(() -> ApiException.notFound("智能体不存在")))
                .toList();
        if (targets.isEmpty()) {
            throw ApiException.badRequest("请选择要应用的智能体");
        }
        long now = System.currentTimeMillis();
        for (Agent a : targets) {
            if (chat) {
                a.setPresetId(presetId);
            } else {
                a.setImagePresetId(presetId);
            }
            a.setUpdatedAt(now);
            agents.save(a);
        }
        return new PresetApplyResult(targets.size());
    }

    /** 取最深一层的异常消息给界面展示（完整异常链记运行日志） */
    private static String rootMessage(Throwable e) {
        String msg = e.getMessage();
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
            if (t.getMessage() != null && !t.getMessage().isBlank()) {
                msg = t.getMessage();
            }
        }
        String text = msg == null ? t.getClass().getSimpleName() : msg.trim();
        return text.length() > 300 ? text.substring(0, 300) + "…" : text;
    }

    private ModelPreset find(String id) {
        return presets.findById(id).orElseThrow(() -> ApiException.notFound("模型预设不存在"));
    }

    private void validate(ModelPresetUpsertRequest req) {
        if (req == null || req.baseUrl() == null || req.baseUrl().isBlank()) {
            throw ApiException.badRequest("API 地址不能为空");
        }
        if (normalizeModels(req.models()).isEmpty()) {
            throw ApiException.badRequest("请至少保留一个模型");
        }
        if (!Str.isBlank(req.protocol()) && !SUPPORTED_PROTOCOLS.contains(req.protocol().trim())) {
            throw ApiException.badRequest("不支持的预设类型：" + req.protocol());
        }
        if (!Str.isBlank(req.reasoningEffort())
                && !SUPPORTED_REASONING_EFFORTS.contains(req.reasoningEffort().trim().toLowerCase())) {
            throw ApiException.badRequest("不支持的推理强度：" + req.reasoningEffort() + "，可选 low/medium/high/xhigh/max");
        }
    }

    /** 模型列表归一化：去空白、去重（保序）；默认模型由用户点选，独立于顺序 */
    private static List<String> normalizeModels(List<String> models) {
        if (models == null || models.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String m : models) {
            if (m == null) {
                continue;
            }
            String t = m.trim();
            if (!t.isEmpty() && !out.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    /** 显示名兜底：请求未带 name 时按 API 地址取域名 */
    private static String deriveName(String baseUrl) {
        try {
            String host = URI.create(baseUrl.trim()).getHost();
            if (host != null && !host.isBlank()) {
                return host;
            }
        } catch (Exception ignore) {
            // 非法地址走下面的纯文本剥离
        }
        String b = baseUrl.trim().replaceAll("^https?://", "");
        int slash = b.indexOf('/');
        return slash > 0 ? b.substring(0, slash) : b;
    }

    /** reasoning_effort 归一化：null/空白按不发送处理，其余小写 */
    private static String normalizeEffort(String value) {
        return Str.isBlank(value) ? "" : value.trim().toLowerCase();
    }


    private void apply(ModelPreset p, ModelPresetUpsertRequest req, boolean isCreate) {
        String name = req.name() == null ? "" : req.name().trim();
        if (name.isEmpty()) {
            name = deriveName(req.baseUrl());
        }
        p.setName(name);
        p.setProtocol(Str.isBlank(req.protocol()) ? PROTOCOL_CHAT : req.protocol().trim());
        p.setBaseUrl(req.baseUrl().trim());
        List<String> models = normalizeModels(req.models());
        p.setModelList(models);
        // 默认模型：请求点选的若不在归一化后的列表内，按列表第一个处理（首次添加即默认第一项）
        String dm = req.defaultModel() == null ? "" : req.defaultModel().trim();
        p.setDefaultModel(models.contains(dm) ? dm : models.get(0));
        p.setRemark(req.remark() == null ? "" : req.remark().trim());
        p.setReasoningEffort(normalizeEffort(req.reasoningEffort()));
        if (req.apiKey() != null && !req.apiKey().isBlank()) {
            p.setApiKey(req.apiKey().trim());
        } else if (isCreate) {
            p.setApiKey("");
        }
    }
}
