package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.Ids;
import com.guyu.agentteam.common.Json;
import com.guyu.agentteam.dto.McpServerDto;
import com.guyu.agentteam.dto.McpServerUpsertRequest;
import com.guyu.agentteam.entity.McpServer;
import com.guyu.agentteam.repository.McpServerRepository;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import com.guyu.agentteam.service.tool.GatedMcpTool;
import com.guyu.agentteam.service.tool.OpRequestSink;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MCP 服务器接入：配置 CRUD + 连接生命周期 + 工具挂载。
 * 连接在启动时（异步）、配置变更时建立/重建；stdio 子进程随连接 close 一并回收。
 * 工具名加服务器前缀防跨服务器重名；每次调用经 {@link GatedMcpTool} 弹审批卡
 * （opType 按服务器细分：mcp_&lt;serverId&gt;）。
 */
@Service
public class McpServerService {

    private static final Logger log = LoggerFactory.getLogger(McpServerService.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

    private final McpServerRepository servers;
    private final com.guyu.agentteam.repository.OperationGrantRepository grants;
    private final tools.jackson.databind.ObjectMapper mapper = Json.mapper();
    /** serverId -> 已连接客户端 */
    private final Map<String, McpClientWrapper> clients = new ConcurrentHashMap<>();
    /** serverId -> 连接时缓存的工具清单（连接后 listTools 一次，挂载与状态展示都读它） */
    private final Map<String, List<McpSchema.Tool>> toolsCache = new ConcurrentHashMap<>();
    /** serverId -> 连接失败原因（连上即清除） */
    private final Map<String, String> errors = new ConcurrentHashMap<>();
    private final ExecutorService connector = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mcp-connector");
        t.setDaemon(true);
        return t;
    });

    public McpServerService(McpServerRepository servers,
                            com.guyu.agentteam.repository.OperationGrantRepository grants) {
        this.servers = servers;
        this.grants = grants;
    }

    /** 启动后异步连接所有启用服务器：连接慢/挂死不拖应用启动 */
    @EventListener(ContextRefreshedEvent.class)
    public void connectAllOnStartup() {
        connector.submit(() -> servers.findByEnabledTrue().forEach(this::connectQuietly));
    }

    @PreDestroy
    public void shutdown() {
        clients.values().forEach(McpClientWrapper::close);
        clients.clear();
        toolsCache.clear();
        connector.shutdownNow();
    }

    // ---------- 查询 ----------

    public List<McpServerDto> list() {
        return servers.findByOrderByNameAsc().stream().map(this::toDto).toList();
    }

    private McpServerDto toDto(McpServer s) {
        boolean connected = clients.containsKey(s.getId());
        List<McpSchema.Tool> tools = toolsCache.getOrDefault(s.getId(), List.of());
        List<McpServerDto.McpToolInfo> toolInfos = tools.stream()
                .map(t -> new McpServerDto.McpToolInfo(t.name(), trim(t.description(), 200)))
                .toList();
        return McpServerDto.of(s, readJsonList(s.getArgs()), connected, tools.size(),
                toolInfos, errors.get(s.getId()));
    }

    // ---------- 配置 CRUD ----------

    /**
     * 增改删不加 @Transactional：save 在自身事务里立即提交，提交后的连接任务才能查到新行——
     * 否则 connector 线程先于事务提交执行 findById 拿到空值，静默跳过连接（新建后永远不连、错误也不回填）
     */
    public McpServerDto create(McpServerUpsertRequest req) {
        validateUpsert(req);
        long now = System.currentTimeMillis();
        McpServer s = new McpServer();
        s.setId(Ids.next());
        s.setCreatedAt(now);
        applyUpsert(s, req, null);
        servers.save(s);
        if (s.isEnabled()) {
            connector.submit(() -> connectQuietly(servers.findById(s.getId()).orElse(null)));
        }
        return toDto(s);
    }

    public McpServerDto update(String id, McpServerUpsertRequest req) {
        validateUpsert(req);
        McpServer s = getEntity(id);
        applyUpsert(s, req, s);
        s.setUpdatedAt(System.currentTimeMillis());
        servers.save(s);
        // 配置或启停变化：断开旧连接，启用的按新配置重连
        disconnect(id);
        if (s.isEnabled()) {
            connector.submit(() -> connectQuietly(servers.findById(id).orElse(null)));
        }
        return toDto(s);
    }

    public void delete(String id) {
        getEntity(id);
        disconnect(id);
        servers.deleteById(id);
        // 清掉该服务器的会话授权孤儿（mcp_<serverId>）：服务器没了授权不该残留
        try {
            grants.deleteByOpType("mcp_" + id);
        } catch (Exception ignored) {
        }
    }

    /** 供自助管理工具读取当前配置（合并修改用） */
    public McpServerDto get(String id) {
        return toDto(getEntity(id));
    }

    /**
     * 手动重连：同步等连接任务跑完再返回——此前提交后台后立即读状态，connected 恒为 false，
     * 前端无论成败都弹「连接失败」。等待上限为连接超时 + 余量，任务仍在跑时返回当下状态。
     */
    public McpServerDto reconnect(String id) {
        McpServer s = getEntity(id);
        disconnect(id);
        if (s.isEnabled()) {
            java.util.concurrent.Future<?> f = connector.submit(
                    () -> connectQuietly(servers.findById(id).orElse(null)));
            try {
                f.get(CONNECT_TIMEOUT.plusSeconds(10).getSeconds(), java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                // 连接仍在后台继续，返回当前状态
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException e) {
                // connectQuietly 内部已吞异常并回填 errors
            }
        }
        return toDto(s);
    }

    private McpServer getEntity(String id) {
        return servers.findById(id).orElseThrow(() -> ApiException.notFound("MCP 服务器不存在"));
    }

    /** env/headers 为 null 表示保持不变（更新时），空对象表示清除 */
    private void applyUpsert(McpServer s, McpServerUpsertRequest req, McpServer old) {
        s.setName(req.name().strip());
        s.setTransport(req.transport());
        s.setCommand(McpServer.T_STDIO.equals(req.transport()) ? req.command().strip() : null);
        s.setArgs(McpServer.T_STDIO.equals(req.transport()) ? writeJsonList(req.args()) : null);
        if (McpServer.T_STDIO.equals(req.transport())) {
            if (req.env() != null) {
                s.setEnv(req.env().isEmpty() ? "" : writeJsonObject(req.env()));
            } else if (old != null) {
                s.setEnv(old.getEnv());
            }
        } else {
            s.setEnv(null);
        }
        s.setUrl(McpServer.T_STDIO.equals(req.transport()) ? null : req.url().strip());
        if (!McpServer.T_STDIO.equals(req.transport())) {
            if (req.headers() != null) {
                s.setHeaders(req.headers().isEmpty() ? "" : writeJsonObject(req.headers()));
            } else if (old != null) {
                s.setHeaders(old.getHeaders());
            }
        } else {
            s.setHeaders(null);
        }
        s.setUsageNote(req.usageNote() == null || req.usageNote().isBlank() ? null : req.usageNote().strip());
        s.setEnabled(req.enabled());
    }

    private void validateUpsert(McpServerUpsertRequest req) {
        if (req.name() == null || req.name().isBlank()) {
            throw ApiException.badRequest("名称不能为空");
        }
        if (!McpServer.T_STDIO.equals(req.transport())
                && !McpServer.T_SSE.equals(req.transport())
                && !McpServer.T_HTTP.equals(req.transport())) {
            throw ApiException.badRequest("传输类型须为 stdio / sse / streamable_http");
        }
        if (McpServer.T_STDIO.equals(req.transport())) {
            if (req.command() == null || req.command().isBlank()) {
                throw ApiException.badRequest("stdio 须填写启动命令");
            }
        } else {
            if (req.url() == null || req.url().isBlank() || !req.url().startsWith("http")) {
                throw ApiException.badRequest("远程服务器须填写 http(s) 地址");
            }
        }
    }

    // ---------- 连接生命周期 ----------

    private void connectQuietly(McpServer s) {
        if (s == null || clients.containsKey(s.getId())) {
            return;
        }
        McpClientWrapper client = null;
        try {
            McpClientBuilder builder = McpClientBuilder.create(safeClientName(s));
            if (McpServer.T_STDIO.equals(s.getTransport())) {
                Map<String, String> env = readJsonObject(s.getEnv());
                List<String> argv = resolveWindowsCommand(s.getCommand(), readJsonList(s.getArgs()));
                builder.stdioTransport(argv.get(0), argv.subList(1, argv.size()),
                        env == null ? Map.of() : env);
            } else {
                Map<String, String> headers = readJsonObject(s.getHeaders());
                if (headers != null && !headers.isEmpty()) {
                    builder.headers(headers);
                }
                if (McpServer.T_SSE.equals(s.getTransport())) {
                    builder.sseTransport(s.getUrl());
                    builder.customizeSseClient(OutboundProxyService.mcpClientCustomizer());
                } else {
                    builder.streamableHttpTransport(s.getUrl());
                    builder.customizeStreamableHttpClient(OutboundProxyService.mcpClientCustomizer());
                }
            }
            client = builder.buildSync();
            client.initialize().block(CONNECT_TIMEOUT);
            List<McpSchema.Tool> tools = client.listTools().block(CONNECT_TIMEOUT);
            if (tools == null) {
                tools = List.of();
            }
            clients.put(s.getId(), client);
            toolsCache.put(s.getId(), tools);
            errors.remove(s.getId());
            log.info("MCP 服务器「{}」已连接：{} 个工具", s.getName(), tools.size());
        } catch (Exception e) {
            // buildSync 已拉起 stdio 子进程：连接失败必须关掉 wrapper（close 会回收子进程），
            // 否则用户每点一次重连就泄漏一个 npx/uvx 进程；成功时已入 clients 表由统一清理负责
            if (client != null) {
                try {
                    client.close();
                } catch (Exception ignored) {
                }
            }
            // 状态里回填给用户看的是短提示（超时翻译成人话），完整异常进运行日志
            String msg = e.getMessage() == null ? "" : e.getMessage();
            String text = msg.contains("Timeout on blocking read")
                    ? "连接超时（" + CONNECT_TIMEOUT.getSeconds() + " 秒无响应），请检查命令或地址是否正确"
                    : e.getClass().getSimpleName() + ": " + trim(msg, 300);
            errors.put(s.getId(), text);
            log.warn("MCP 服务器「{}」连接失败：{}", s.getName(), e.toString(), e);
        }
    }

    /**
     * Windows 下 npx/npm/uvx 等实际是 .cmd 批处理，进程无法直接拉起（表现为 initialize 挂到超时）——
     * 用 where 查命令真身，是 .cmd/.bat 就自动包一层 cmd /c；cmd 自身或非 Windows 原样返回。
     */
    private List<String> resolveWindowsCommand(String command, List<String> args) {
        List<String> argv = new java.util.ArrayList<>();
        argv.add(command);
        argv.addAll(args);
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return argv;
        }
        String lower = command == null ? "" : command.toLowerCase().strip();
        if (lower.equals("cmd") || lower.equals("cmd.exe")) {
            return argv;
        }
        try {
            Process p = new ProcessBuilder("where", command).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            for (String line : out.split("\r?\n")) {
                String t = line.trim().toLowerCase();
                if (t.endsWith(".cmd") || t.endsWith(".bat")) {
                    List<String> wrapped = new java.util.ArrayList<>();
                    wrapped.add("cmd");
                    wrapped.add("/c");
                    wrapped.addAll(argv);
                    return wrapped;
                }
            }
        } catch (Exception ignored) {
            // where 失败按原样尝试，由后续连接超时/报错兜底
        }
        return argv;
    }

    private void disconnect(String serverId) {
        McpClientWrapper c = clients.remove(serverId);
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // 关停失败不影响删除流程
            }
        }
        toolsCache.remove(serverId);
        errors.remove(serverId);
    }

    // ---------- 工具挂载 ----------

    /**
     * 把所有已连接启用服务器的工具注册进工具箱（单聊/群聊成员/编排者三个入口共用）。
     * registeredNames 收集已用工具名防重；微信轮传入 sink=null 直接跳过（无法弹卡必被拒）。
     */
    public int registerInto(Toolkit toolkit, Set<String> registeredNames,
                            String serverId, OpRequestSink sink) {
        McpClientWrapper client = clients.get(serverId);
        if (client == null) {
            return 0;
        }
        McpServer s = servers.findById(serverId).orElse(null);
        if (s == null || !s.isEnabled()) {
            return 0;
        }
        String displayName = s.getName();
        String opType = "mcp_" + s.getId();
        int n = 0;
        for (McpSchema.Tool tool : toolsCache.getOrDefault(serverId, List.of())) {
            String base = safeClientName(s) + "_" + tool.name();
            String name = base;
            int i = 2;
            while (registeredNames.contains(name)) {
                name = base + "_" + i++;
            }
            registeredNames.add(name);
            toolkit.registerAgentTool(
                    new GatedMcpTool(client, tool, name, displayName, opType, sink));
            n++;
        }
        return n;
    }

    /** 已连接且启用的服务器 id 列表（工具箱挂载入口遍历用） */
    public List<String> connectedEnabledIds() {
        return servers.findByEnabledTrue().stream()
                .filter(s -> clients.containsKey(s.getId()))
                .map(McpServer::getId)
                .toList();
    }

    /**
     * 已连接启用服务器的使用说明块（挂载工具的回合注入系统提示）：让模型知道每台服务器的
     * 适用边界与推荐用法，避免拿错服务器干活（如用只有 D:/mcp-demo 根目录的文件服务器去查工作区）。
     * 没有任何说明时返回 null（提示词不加块）。
     */
    public String usageNotes() {
        List<String> lines = new ArrayList<>();
        for (McpServer s : servers.findByEnabledTrue()) {
            if (!clients.containsKey(s.getId())) {
                continue;
            }
            String note = s.getUsageNote() == null ? "" : s.getUsageNote().strip();
            if (!note.isEmpty()) {
                lines.add("【" + s.getName() + "】" + note);
            }
        }
        if (lines.isEmpty()) {
            return null;
        }
        return "【MCP 服务器使用说明】以下外部服务器已接入，调用其工具前先核对适用边界，别用错服务器：\n"
                + String.join("\n", lines);
    }

    /** 工具名前缀用：仅保留字母数字下划线，全空则回退 mcp */
    private String safeClientName(McpServer s) {
        String slug = s.getName() == null ? "" : s.getName().replaceAll("[^A-Za-z0-9_]", "_");
        slug = slug.replaceAll("_+", "_").replaceAll("^_+|_+$", "").toLowerCase();
        return slug.isBlank() ? "mcp" : slug;
    }

    // ---------- JSON 读写 ----------

    private List<String> readJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return List.of(mapper.readValue(json, String[].class));
        } catch (Exception e) {
            return List.of();
        }
    }

    private String writeJsonList(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        try {
            return mapper.writeValueAsString(list);
        } catch (Exception e) {
            return "";
        }
    }

    private Map<String, String> readJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String writeJsonObject(Map<String, String> map) {
        try {
            return mapper.writeValueAsString(map);
        } catch (Exception e) {
            return "";
        }
    }

    private String trim(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
