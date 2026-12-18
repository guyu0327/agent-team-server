package com.guyu.agentteam.service.orchestration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guyu.agentteam.service.OutboundProxyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 模型推理能力目录：models.dev 社区目录的第一方官方条目瘦身快照，双层来源：
 * 用户数据目录快照（data/catalog/models-catalog.json，运行时自动刷新产物）优先，
 * jar 内置快照（catalog/models-catalog.json，scripts/update_model_catalog.py 发版时生成）兜底首次启动。
 *
 * 运行时刷新：启动后异步检查 TTL（7 天），到期即拉 models.dev 原始数据（整包约 7MB），
 * 在 Java 端按与生成脚本同款规则瘦身（第一方白名单 / 尾缀剥离归并 / 丢无档位条目），
 * 原子写盘 + 内存热替换；失败静默保留旧数据，不阻塞启动、不影响对话主链路。
 *
 * 职责边界：目录只描述「模型事实」——原生支持哪些档位、或明确不支持推理；
 * 「协议机制」由 AgentModelFactory 决定（anthropic adaptive / gemini budget|level / openai reasoning_effort）。
 * 查找优先于正则分代推导（目录数据随上游更新），未命中回落推导，两路都未识别则按未知模型保守处理。
 *
 * 查找规则：小写精确匹配；未命中则用与生成端同款的尾缀剥离规则（8 位日期/-preview/-customtools/-latest，
 * 可叠加剥离）从模型名自身派生候选键再查——claude-sonnet-5-20260101 这类带日期变体因此命中
 * claude-sonnet-5 条目；不做目录 id 的前缀扫描：gpt-5.1-codex-max 这类「同前缀不同模型」不能被
 * gpt-5.1 的能力误伤。
 */
public final class ModelCatalog {

    private static final Logger log = LoggerFactory.getLogger(ModelCatalog.class);

    /** 上游固定数据源（只解析 JSON 不执行；响应超 20MB 视为异常丢弃） */
    private static final String CATALOG_URL = "https://models.dev/api.json";
    private static final int MAX_BYTES = 20 * 1024 * 1024;
    /** 自动刷新间隔：用户目录快照超过该时长才在启动时重新拉取 */
    private static final long TTL_MS = Duration.ofDays(7).toMillis();

    /**
     * 用户数据目录快照（与 db 同区）。默认相对服务工作目录（开发兜底）；
     * 打包态由 Electron 传 --app.catalog.dir=<userData>/data/catalog 定位（随 ModelCatalogRefresher 启动时注入）。
     */
    private static volatile Path overrideDir = Path.of("data", "catalog");

    private static Path overrideFile() {
        return overrideDir.resolve("models-catalog.json");
    }

    /** 注入运行时快照目录（打包态由启动器传入；空值忽略保持默认） */
    public static void configureOverrideDir(String dir) {
        if (dir != null && !dir.isBlank()) {
            overrideDir = Path.of(dir).toAbsolutePath().normalize();
        }
    }

    /** 第一方官方供应商白名单（models.dev 的 provider id，与 scripts/update_model_catalog.py 一致） */
    private static final Set<String> WHITELIST = Set.of(
            "anthropic", "openai", "google", "google-vertex", "google-vertex-anthropic",
            "deepseek", "moonshotai", "moonshotai-cn", "kimi-code-plan-cn", "kimi-code-plan-global",
            "minimax", "minimax-cn", "minimax-cn-coding-plan", "minimax-coding-plan",
            "xai", "zai", "zai-coding-plan");

    private static final List<String> FIVE = List.of("low", "medium", "high", "xhigh", "max");

    /** 尾缀剥离规则（与 scripts/update_model_catalog.py 生成端一致） */
    private static final Pattern STRIP_SUFFIX = Pattern.compile("(?:-\\d{8}|-preview|-customtools|-latest)$");

    /**
     * 目录条目：reasoning=是否推理模型；efforts=官方档位集（∩五档，低→高有序）；budget=官方预算区间 [min,max]（可空）；
     * context/output=官方上下文与最大输出 token 上限（可空）；inputMods=除文本外的输入模态（image/pdf…），
     * null=官方未标模态数据（未知，视觉门控不剥离）、空表=官方标纯文本（视觉门控剥离）；
     * toolCall=是否支持函数调用、temperature=是否接受温度参数（均官方标注，可空；temperature=false 为硬约束）；
     * releaseDate=官方发布日期 YYYY-MM-DD（可空，归并取最新）；priceIn/priceOut=每百万 tokens 输入/输出价格（美元，可空，
     * 归并取发布日期最新变体的价格）
     */
    public record Entry(boolean reasoning, List<String> efforts, int[] budget, Long context, Long output,
                        List<String> inputMods, Boolean toolCall, Boolean temperature, String releaseDate,
                        Double priceIn, Double priceOut) {
        public boolean hasEfforts() {
            return !efforts.isEmpty();
        }
    }

    /** 内存快照：模型条目 + 元信息（generated=生成日期；overrideActive=是否来自运行时刷新的用户目录快照） */
    public record Snapshot(Map<String, Entry> models, String generated, boolean overrideActive) {
        static final Snapshot EMPTY = new Snapshot(Map.of(), "", false);
    }

    /** 目录状态（设置页展示） */
    public record Status(int count, String generated, boolean overrideActive) {
    }

    private static volatile Snapshot snapshot;

    /** 刷新互斥标志：网络阶段在锁外执行，用它防并发刷新 */
    private static final AtomicBoolean REFRESHING = new AtomicBoolean(false);

    private ModelCatalog() {
    }

    /** 当前快照（懒加载：用户目录快照 → 内置快照 → 空） */
    private static Snapshot current() {
        Snapshot s = snapshot;
        if (s == null) {
            synchronized (ModelCatalog.class) {
                if (snapshot == null) {
                    snapshot = load();
                }
                s = snapshot;
            }
        }
        return s;
    }

    /** 查找模型能力条目；未收录返回 null（调用方回落正则推导） */
    public static Entry lookup(String modelName) {
        Map<String, Entry> map = current().models();
        if (map.isEmpty() || modelName == null || modelName.isBlank()) {
            return null;
        }
        String n = modelName.toLowerCase(Locale.ROOT).strip();
        if (n.isEmpty()) {
            return null;
        }
        Entry exact = map.get(n);
        if (exact != null) {
            return exact;
        }
        // 网关/中转命名（workbuddy/deepseek-flash 等）：预设模型列表普遍携带网关路由前缀，
        // 真正的模型 ID 在首段「vendor/」之后——剥掉前缀查裸名，再走尾缀级联
        int slash = n.indexOf('/');
        if (slash >= 0) {
            String tail = n.substring(slash + 1).strip();
            if (!tail.isEmpty()) {
                Entry e = map.get(tail);
                if (e != null) {
                    return e;
                }
                return cascadeOf(map, tail);
            }
        }
        return cascadeOf(map, n);
    }

    /** 剥离自身尾缀派生候选键（与生成端同规则，可叠加），逐级回查 */
    private static Entry cascadeOf(Map<String, Entry> map, String key) {
        String base = key;
        while (true) {
            String next = STRIP_SUFFIX.matcher(base).replaceFirst("");
            if (next.equals(base)) {
                return null;
            }
            base = next;
            Entry e = map.get(base);
            if (e != null) {
                return e;
            }
        }
    }

    /** 目录状态（设置页展示） */
    public static Status status() {
        Snapshot s = current();
        return new Status(s.models().size(), s.generated(), s.overrideActive());
    }

    /** 目录单条条目（规格库页展示）：id + 推理事实全字段 */
    public record CatalogEntry(String id, boolean reasoning, List<String> efforts, int[] budget, Long context, Long output,
                               List<String> inputMods, Boolean toolCall, Boolean temperature, String releaseDate,
                               Double priceIn, Double priceOut) {
    }

    /** 全量条目，按 id 字典序：供规格库页列表展示（前端按发布时间排序展示） */
    public static List<CatalogEntry> entries() {
        return current().models().entrySet().stream()
                .map(e -> new CatalogEntry(e.getKey(), e.getValue().reasoning(), e.getValue().efforts(), e.getValue().budget(),
                        e.getValue().context(), e.getValue().output(), e.getValue().inputMods(),
                        e.getValue().toolCall(), e.getValue().temperature(), e.getValue().releaseDate(),
                        e.getValue().priceIn(), e.getValue().priceOut()))
                .sorted(Comparator.comparing(CatalogEntry::id))
                .toList();
    }

    /**
     * 启动时检查（后台线程调用）：用户目录快照缺失或超过 TTL 才拉取刷新，其余情况零流量。
     * 全程失败静默——错误只进日志，绝不影响启动与对话主链路。
     */
    public static void refreshIfStale() {
        try {
            Path file = overrideFile();
            if (Files.isRegularFile(file)) {
                long age = System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis();
                if (age < TTL_MS) {
                    return;
                }
            }
        } catch (Exception e) {
            log.warn("模型能力目录 TTL 检查失败，按需执行刷新", e);
        }
        String err = refresh();
        if (err != null) {
            log.info("模型能力目录自动刷新未完成：{}", err);
        }
    }

    /** 立即刷新（手动按钮/启动检查共用）：拉取→瘦身（锁外）→原子写盘+热替换（锁内）。返回 null=成功，否则为短错误消息 */
    public static String refresh() {
        // 防并发刷新（启动检查与手动按钮可能同时触发）；网络 I/O 绝不持锁——
        // 否则 lookup/status 会跟随网络最长等待，对话建模型路径被整体拖死
        if (!REFRESHING.compareAndSet(false, true)) {
            return "已有刷新在进行，请稍候";
        }
        try {
            byte[] raw = fetch();
            JsonNode root = new ObjectMapper().readTree(raw);
            Map<String, Entry> models = transform(root);
            if (models.isEmpty()) {
                return "上游数据解析为空，已保留现有目录";
            }
            Snapshot snap = new Snapshot(models, LocalDate.now().toString(), true);
            synchronized (ModelCatalog.class) {
                writeOverride(snap);
                snapshot = snap;
            }
            log.info("模型能力目录已刷新：{} 条（写入 {}）", models.size(), overrideFile());
            return null;
        } catch (Exception e) {
            log.warn("模型能力目录刷新失败，保留现有数据", e);
            return shortMessage(e);
        } finally {
            REFRESHING.set(false);
        }
    }

    /** 重置：删除运行时刷新产物，回落 jar 内置快照（之后的启动仍会按 TTL 自动刷新） */
    public static Status reset() {
        synchronized (ModelCatalog.class) {
            try {
                Files.deleteIfExists(overrideFile());
            } catch (Exception e) {
                log.warn("模型能力目录重置删除失败", e);
            }
            snapshot = load();
            return status();
        }
    }

    // ===== 内部实现 =====

    /** 报错分层：用户消息短且可操作（异常链与完整参数已进日志） */
    private static String shortMessage(Exception e) {
        String m = e.getMessage();
        String raw = (m == null || m.isBlank()) ? e.getClass().getSimpleName() : m.trim();
        if (e instanceof java.net.ConnectException
                || raw.contains("connect timed out")
                || raw.contains("Connection refused")
                || raw.contains("Connection reset")) {
            return "网络连接失败，请检查网络与出站代理设置后重试";
        }
        if (e instanceof java.net.UnknownHostException) {
            return "无法解析数据源地址，请检查 DNS 或出站代理设置";
        }
        return raw.length() > 200 ? raw.substring(0, 200) + "…" : raw;
    }

    /** 拉取死线（秒）：网络全阶段的硬上限。send 之外再套一层 Future 超时——实测 JDK 请求超时到响应头即停表，
     * body 阶段代理静默断流时永不触发（ofInputStream/ofByteArray 皆然），须自行强制中止 */
    private static final int FETCH_DEADLINE_SECONDS = 60;

    private static final ExecutorService FETCH_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "catalog-fetch");
        t.setDaemon(true);
        return t;
    });

    /**
     * 拉取上游原始数据：跟随系统代理（与模型请求同一套出站），全阶段受 FETCH_DEADLINE_SECONDS 硬死线约束；
     * 超过 20MB 上限按异常丢弃（正常整包约 7MB）。
     * 踩坑记录：ofInputStream 在 send 返回后由调用方读流，读端会因代理断流永久 park；换 ofByteArray 后
     * HttpRequest.timeout 同样只覆盖到响应头（实测 60s 设置下 3 分钟不抛），故统一用外层死线兜底，
     * 超时 cancel(true) 中断 send 使其抛异常并关闭连接。
     */
    private static byte[] fetch() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .proxy(OutboundProxyService.selector())
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(CATALOG_URL))
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();
        Future<HttpResponse<byte[]>> fut = FETCH_POOL.submit(() -> client.send(req, HttpResponse.BodyHandlers.ofByteArray()));
        HttpResponse<byte[]> resp;
        try {
            resp = fut.get(FETCH_DEADLINE_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            fut.cancel(true);
            throw new IllegalStateException("目录拉取超时（" + FETCH_DEADLINE_SECONDS + " 秒），已中止");
        } catch (ExecutionException ee) {
            Throwable c = ee.getCause();
            if (c instanceof Exception ex) {
                throw ex;
            }
            throw new IllegalStateException(c == null ? "拉取失败" : c.toString(), c);
        }
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode());
        }
        byte[] body = resp.body();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("响应体为空");
        }
        if (body.length > MAX_BYTES) {
            throw new IllegalStateException("响应超过 20MB 上限，已丢弃");
        }
        return body;
    }

    /**
     * api.json（供应商→模型）按生成脚本同款规则瘦身：
     * 1) 仅第一方白名单供应商；2) 只留推理模型（reasoning=true）或支持文本输入的非推理模型；
     * 3) 仅 toggle 无档位 knob 的条目丢弃（服务端回落正则推导）；
     * 4) 尾缀剥离归并：effort 档位取并集（∩五档），budget 取 min 最小/max 最大，context/output 取上限最大，
     *    输入模态取并集，tool_call true 优先，temperature false 优先（硬约束）；
     * 5) budget 仅在 min+max 齐全时保留。
     */
    public static Map<String, Entry> transform(JsonNode apiJson) {
        Map<String, Merged> merged = new HashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> pit = apiJson.fields(); pit.hasNext(); ) {
            Map.Entry<String, JsonNode> provider = pit.next();
            if (!WHITELIST.contains(provider.getKey())) {
                continue;
            }
            JsonNode models = provider.getValue().get("models");
            if (models == null || !models.isObject()) {
                continue;
            }
            for (Iterator<Map.Entry<String, JsonNode>> mit = models.fields(); mit.hasNext(); ) {
                Map.Entry<String, JsonNode> e = mit.next();
                JsonNode m = e.getValue();
                JsonNode r = m.get("reasoning");
                boolean isTrue = r != null && r.isBoolean() && r.asBoolean();
                boolean isFalse = r != null && r.isBoolean() && !r.asBoolean();
                boolean textInput = hasTextInput(m.get("modalities"));
                // 非文本输入（embedding/tts/image 等）一律丢弃；非推理但支持文本输入的保留
                if (!(isTrue || (isFalse && textInput))) {
                    continue;
                }
                Set<String> efforts = new java.util.HashSet<>();
                int[] budget = null;
                JsonNode opts = m.get("reasoning_options");
                if (opts != null && opts.isArray()) {
                    for (JsonNode o : opts) {
                        String type = o.path("type").asText("");
                        if ("effort".equals(type)) {
                            JsonNode values = o.get("values");
                            if (values != null && values.isArray()) {
                                for (JsonNode v : values) {
                                    String s = v.asText("");
                                    if (FIVE.contains(s)) {
                                        efforts.add(s);
                                    }
                                }
                            }
                        } else if ("budget_tokens".equals(type)) {
                            JsonNode mn = o.get("min");
                            JsonNode mx = o.get("max");
                            if (mn != null && mn.isNumber() && mx != null && mx.isNumber()) {
                                int min = mn.asInt();
                                int max = mx.asInt();
                                budget = budget == null ? new int[]{min, max}
                                        : new int[]{Math.min(budget[0], min), Math.max(budget[1], max)};
                            }
                        }
                    }
                }
                // 仅 toggle 无档位 knob：无判别价值，丢弃（服务端回落正则）
                if (isTrue && efforts.isEmpty() && budget == null) {
                    continue;
                }
                // 新字段：token 上限 / 输入模态 / 工具调用 / 温度标注 / 发布日期
                JsonNode limit = m.get("limit");
                Long ctx = limit != null && limit.path("context").isNumber() ? limit.path("context").asLong() : null;
                Long maxOut = limit != null && limit.path("output").isNumber() ? limit.path("output").asLong() : null;
                List<String> mods = new ArrayList<>();
                // 官方是否给了模态数据：给了但只有 text（纯文本模型）与没给（数据缺失）是两回事——
                // 视觉门控只剥前者（[]），后者保持未知不门控（回落原行为）
                boolean modsKnown = false;
                JsonNode inMods = m.path("modalities").get("input");
                if (inMods != null && inMods.isArray()) {
                    modsKnown = true;
                    for (JsonNode v : inMods) {
                        String s = v.asText("");
                        if (!s.isEmpty() && !"text".equals(s)) {
                            mods.add(s);
                        }
                    }
                }
                JsonNode tc = m.get("tool_call");
                Boolean toolCall = tc != null && tc.isBoolean() ? tc.asBoolean() : null;
                JsonNode tv = m.get("temperature");
                Boolean temp = tv != null && tv.isBoolean() ? tv.asBoolean() : null;
                JsonNode rdNode = m.get("release_date");
                String rd = rdNode != null && rdNode.isTextual() ? rdNode.asText() : null;
                JsonNode cost = m.get("cost");
                Double pi = cost != null && cost.path("input").isNumber() ? cost.path("input").asDouble() : null;
                Double po = cost != null && cost.path("output").isNumber() ? cost.path("output").asDouble() : null;
                String base = e.getKey().toLowerCase(Locale.ROOT);
                while (true) {
                    String next = STRIP_SUFFIX.matcher(base).replaceFirst("");
                    if (next.equals(base)) {
                        break;
                    }
                    base = next;
                }
                Merged g = merged.computeIfAbsent(base, k -> new Merged());
                g.reasoning |= isTrue;
                g.efforts.addAll(efforts);
                if (budget != null) {
                    g.budget = g.budget == null ? budget
                            : new int[]{Math.min(g.budget[0], budget[0]), Math.max(g.budget[1], budget[1])};
                }
                if (ctx != null) {
                    g.context = Math.max(g.context, ctx);
                }
                if (maxOut != null) {
                    g.output = Math.max(g.output, maxOut);
                }
                g.inputMods.addAll(mods);
                g.modsKnown |= modsKnown;
                // true 优先：任一变体支持函数调用即视为支持
                if (toolCall != null) {
                    g.toolCall = Boolean.TRUE.equals(g.toolCall) || toolCall;
                }
                // false 优先：temperature=false 是硬约束，任一变体不接受即不接受
                if (temp != null) {
                    boolean existing = g.temperature == null || g.temperature;
                    g.temperature = existing && temp;
                }
                // 发布日期取最新（ISO 日期字典序即时间序）；价格跟随发布日期最新的变体（缺失字段保留旧值）
                if (rd != null && (g.releaseDate == null || rd.compareTo(g.releaseDate) > 0)) {
                    g.releaseDate = rd;
                    if (pi != null) {
                        g.priceIn = pi;
                    }
                    if (po != null) {
                        g.priceOut = po;
                    }
                } else if (g.releaseDate == null && g.priceIn == null && pi != null) {
                    // 全部变体都无日期时的兜底：首个带价格的生效
                    g.priceIn = pi;
                    if (po != null) {
                        g.priceOut = po;
                    }
                }
            }
        }
        Map<String, Entry> out = new HashMap<>();
        for (Map.Entry<String, Merged> e : merged.entrySet()) {
            Merged g = e.getValue();
            List<String> sorted = new ArrayList<>(g.efforts);
            sorted.sort(Comparator.comparingInt(FIVE::indexOf));
            out.put(e.getKey(), new Entry(g.reasoning, List.copyOf(sorted), g.budget,
                    g.context > 0 ? g.context : null,
                    g.output > 0 ? g.output : null,
                    // null=官方未标模态（未知不门控），空表=官方标纯文本（视觉门控剥离）
                    g.modsKnown ? List.copyOf(g.inputMods) : null,
                    g.toolCall, g.temperature, g.releaseDate, g.priceIn, g.priceOut));
        }
        return out;
    }

    private static boolean hasTextInput(JsonNode modalities) {
        if (modalities == null) {
            return false;
        }
        JsonNode input = modalities.get("input");
        if (input == null || !input.isArray()) {
            return false;
        }
        for (JsonNode v : input) {
            if ("text".equals(v.asText())) {
                return true;
            }
        }
        return false;
    }

    private static final class Merged {
        boolean reasoning;
        final Set<String> efforts = new java.util.HashSet<>();
        int[] budget;
        long context, output;
        final Set<String> inputMods = new java.util.TreeSet<>();
        /** 任一变体带官方模态数据：决定 Entry.inputMods 是空表（纯文本）还是 null（未知） */
        boolean modsKnown;
        Boolean toolCall;
        Boolean temperature;
        String releaseDate;
        Double priceIn, priceOut;
    }

    /** 写用户目录快照：临时文件 + 原子替换（不支持原子移动的文件系统回落普通替换） */
    private static void writeOverride(Snapshot snap) throws Exception {
        Path file = overrideFile();
        Files.createDirectories(file.getParent());
        ObjectMapper om = new ObjectMapper();
        ObjectNode root = om.createObjectNode();
        root.put("generated", snap.generated());
        root.put("source", CATALOG_URL);
        ObjectNode models = root.putObject("models");
        for (Map.Entry<String, Entry> e : snap.models().entrySet()) {
            Entry v = e.getValue();
            ObjectNode o = models.putObject(e.getKey());
            o.put("r", v.reasoning());
            if (v.hasEfforts()) {
                ArrayNode arr = o.putArray("e");
                v.efforts().forEach(arr::add);
            }
            if (v.budget() != null) {
                ArrayNode b = o.putArray("b");
                b.add(v.budget()[0]);
                b.add(v.budget()[1]);
            }
            if (v.context() != null) {
                o.put("ctx", v.context());
            }
            if (v.output() != null) {
                o.put("out", v.output());
            }
            // null（官方未标模态）省略；空表（官方标纯文本）写 []——视觉门控据此区分「未知」与「确定不支持」
            if (v.inputMods() != null) {
                ArrayNode mm = o.putArray("m");
                v.inputMods().forEach(mm::add);
            }
            if (v.toolCall() != null) {
                o.put("tc", v.toolCall());
            }
            if (v.temperature() != null) {
                o.put("t", v.temperature());
            }
            if (v.releaseDate() != null) {
                o.put("rd", v.releaseDate());
            }
            if (v.priceIn() != null) {
                o.put("pi", v.priceIn());
            }
            if (v.priceOut() != null) {
                o.put("po", v.priceOut());
            }
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, om.writeValueAsString(root), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception atomicUnsupported) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 双层加载：用户目录快照优先（缺失/损坏回落内置），内置兜底，全失败回落空目录 */
    private static Snapshot load() {
        Snapshot override = readLocal(overrideFile(), true);
        if (override != null) {
            log.info("模型能力目录已加载：{} 条（{}，generated={}）", override.models().size(), "运行时快照", override.generated());
            return override;
        }
        Snapshot builtin = readClasspath();
        if (builtin != null) {
            return builtin;
        }
        return Snapshot.EMPTY;
    }

    private static Snapshot readLocal(Path file, boolean overrideActive) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(file);
            return parse(bytes, overrideActive);
        } catch (Exception e) {
            log.warn("模型能力目录本地快照读取失败：{}", file, e);
            return null;
        }
    }

    private static Snapshot readClasspath() {
        try (InputStream in = ModelCatalog.class.getResourceAsStream("/catalog/models-catalog.json")) {
            if (in == null) {
                log.warn("模型能力目录缺失（catalog/models-catalog.json 不在 classpath），推理档位识别回落正则推导");
                return null;
            }
            return parse(in.readAllBytes(), false);
        } catch (Exception e) {
            log.warn("模型能力目录内置快照加载失败，推理档位识别回落正则推导", e);
            return null;
        }
    }

    /** 解析瘦身快照 JSON → Snapshot（双层来源共用）；解析失败返回 null 由调用方回落 */
    private static Snapshot parse(byte[] bytes, boolean overrideActive) throws Exception {
        JsonNode root = new ObjectMapper().readTree(bytes);
        JsonNode models = root.get("models");
        if (models == null || !models.isObject()) {
            throw new IllegalStateException("缺少 models 对象");
        }
        Map<String, Entry> map = new HashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = models.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode v = e.getValue();
            List<String> efforts = new ArrayList<>();
            JsonNode ev = v.get("e");
            if (ev != null && ev.isArray()) {
                ev.forEach(x -> efforts.add(x.asText()));
            }
            // 按「低→高」归序，clampEffort 依赖 EFFORT_ORDER 全序
            efforts.sort(Comparator.comparingInt(FIVE::indexOf));
            int[] budget = null;
            JsonNode bv = v.get("b");
            if (bv != null && bv.isArray() && bv.size() == 2) {
                budget = new int[]{bv.get(0).asInt(), bv.get(1).asInt()};
            }
            Long context = v.hasNonNull("ctx") && v.get("ctx").isNumber() ? v.get("ctx").asLong() : null;
            Long output = v.hasNonNull("out") && v.get("out").isNumber() ? v.get("out").asLong() : null;
            List<String> mods = null; // m 省略=官方未标模态（null，不门控）；[]=官方标纯文本
            JsonNode mv = v.get("m");
            if (mv != null && mv.isArray()) {
                List<String> parsed = new ArrayList<>();
                mv.forEach(x -> {
                    String s = x.asText("");
                    if (!s.isEmpty()) {
                        parsed.add(s);
                    }
                });
                mods = parsed;
            }
            JsonNode tcv = v.get("tc");
            Boolean toolCall = tcv != null && tcv.isBoolean() ? tcv.asBoolean() : null;
            JsonNode tvv = v.get("t");
            Boolean temp = tvv != null && tvv.isBoolean() ? tvv.asBoolean() : null;
            String releaseDate = v.hasNonNull("rd") && v.get("rd").isTextual() ? v.get("rd").asText() : null;
            Double priceIn = v.hasNonNull("pi") && v.get("pi").isNumber() ? v.get("pi").asDouble() : null;
            Double priceOut = v.hasNonNull("po") && v.get("po").isNumber() ? v.get("po").asDouble() : null;
            map.put(e.getKey(), new Entry(v.path("r").asBoolean(false), List.copyOf(efforts), budget,
                    context, output, mods, toolCall, temp, releaseDate, priceIn, priceOut));
        }
        return new Snapshot(map, root.path("generated").asText(""), overrideActive);
    }
}
