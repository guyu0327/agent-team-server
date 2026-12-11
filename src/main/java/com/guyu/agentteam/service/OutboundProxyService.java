package com.guyu.agentteam.service;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.dto.OutboundProxyDto;
import io.agentscope.core.model.transport.ProxyConfig;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 网络代理：出站请求的代理方式三选一（app_settings key=web.proxyMode / web.proxyAddress）——
 * 直接连接（direct，全部直连）、跟随系统（system，默认：JDK 默认 ProxySelector 读操作系统代理设置，
 * 需 JVM 启动参数 -Djava.net.useSystemProxies=true）、手动配置（manual，指定 http://host:port）。
 * 覆盖全部「Java 直连类出站请求」：联网搜索/网页抓取、文生图、对话模型（OpenAI 兼容/Anthropic/Gemini）、
 * MCP 远程服务器与 QQ/微信/语音转写通道；浏览器自动化（Playwright 真实浏览器）天生跟随系统代理，同此行为。
 * 修改立即生效：统一动态 ProxySelector 每次请求读当前模式；对话模型按检测值缓存传输层（键=实际代理地址），
 * 模式/地址变化下一轮自动重建。
 * 本机回环/内网/链路本地/单标签主机名始终绕过代理；代理连不通不自动回落直连（失败带代理地址可见）。
 */
@Service
public class OutboundProxyService {

    public static final String MODE_DIRECT = "direct";
    public static final String MODE_SYSTEM = "system";
    public static final String MODE_MANUAL = "manual";

    private static final String KEY_MODE = "web.proxyMode";
    private static final String KEY_ADDRESS = "web.proxyAddress";

    private static final List<String> MODES = List.of(MODE_DIRECT, MODE_SYSTEM, MODE_MANUAL);

    /** 当前生效状态（模式 + 手动地址）：不可变整体替换，读侧无锁 */
    private record State(String mode, String address) {
    }

    private static volatile State state = new State(MODE_SYSTEM, "");

    private final SettingsStore store;

    public OutboundProxyService(SettingsStore store) {
        this.store = store;
    }

    /** 启动同步存量配置（ApplicationReady 时库已就绪） */
    @EventListener(ApplicationReadyEvent.class)
    public void loadOnStartup() {
        state = readState();
    }

    public OutboundProxyDto status() {
        return toDto(state);
    }

    /**
     * 保存：mode 必须是三值之一；manual 需要 format 合法的地址（裸 host:port 补 http:// 归一化），
     * 其余模式忽略地址。保存即时生效。
     */
    public OutboundProxyDto save(String mode, String address) {
        String m = mode == null ? "" : mode.trim();
        if (!MODES.contains(m)) {
            throw ApiException.badRequest("未知代理模式：" + m + "（应为 direct/system/manual）");
        }
        String v = "";
        if (MODE_MANUAL.equals(m)) {
            v = normalize(address == null ? "" : address.trim());
            if (parse(v) == null) {
                throw ApiException.badRequest("代理地址格式应为 http://主机:端口，例如 http://127.0.0.1:7897");
            }
        }
        store.write(KEY_MODE, m);
        store.write(KEY_ADDRESS, v);
        state = new State(m, v);
        return toDto(state);
    }

    /** 各 HttpClient 构建处挂载入口：出站按当前模式走 */
    public static ProxySelector selector() {
        return SELECTOR;
    }

    /**
     * 对话模型代理：供 AgentModelFactory 构建 JdkHttpTransport / Anthropic / Gemini 时取用；
     * 当前模式无代理（direct，或 system/manual 检测解析不到）返回 null。
     */
    public static ProxyConfig modelProxyConfig() {
        InetSocketAddress addr = currentProxyAddress();
        return addr == null ? null : ProxyConfig.http(addr.getHostName(), addr.getPort());
    }

    /** MCP 远程传输的 HttpClient.Builder 定制钩子（经 McpClientBuilder.customizeSseClient 等接入） */
    public static Consumer<java.net.http.HttpClient.Builder> mcpClientCustomizer() {
        return b -> b.proxy(SELECTOR);
    }

    /** 统一动态选择器：内网绕过后按模式取代理，每次请求实时读当前状态 */
    private static final ProxySelector SELECTOR = new ProxySelector() {
        @Override
        public List<Proxy> select(URI uri) {
            if (uri == null || bypass(uri)) {
                return List.of(Proxy.NO_PROXY);
            }
            InetSocketAddress addr = currentProxyAddress();
            return addr == null ? List.of(Proxy.NO_PROXY) : List.of(new Proxy(Proxy.Type.HTTP, addr));
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
            // 代理连不通不自动回落直连：失败保持可见（报错里带代理地址），避免「配了代理却悄悄直连」的误解
        }
    };

    /** 当前模式的实际代理地址：manual=解析手动地址；system=探测系统代理；direct/解析失败=null */
    private static InetSocketAddress currentProxyAddress() {
        State s = state;
        return switch (s.mode()) {
            case MODE_MANUAL -> parse(s.address());
            case MODE_SYSTEM -> systemProxySocketAddress();
            default -> null;
        };
    }

    /** 系统代理地址探测：经 JDK 默认选择器问一个中性公网地址，未检测到返回 null */
    private static InetSocketAddress systemProxySocketAddress() {
        try {
            List<Proxy> sys = ProxySelector.getDefault().select(URI.create("https://example.com"));
            for (Proxy p : sys) {
                if (p.type() == Proxy.Type.HTTP && p.address() instanceof InetSocketAddress a) {
                    return a;
                }
            }
        } catch (Exception ignored) {
            // 检测失败按无系统代理处理
        }
        return null;
    }

    private State readState() {
        String mode = store.read(KEY_MODE);
        String address = store.read(KEY_ADDRESS);
        if (mode == null || !MODES.contains(mode)) {
            return new State(MODE_SYSTEM, "");
        }
        return new State(mode, address == null ? "" : address);
    }

    private static OutboundProxyDto toDto(State s) {
        return new OutboundProxyDto(s.mode(), s.address());
    }

    /** 裸 host:port 补 http:// 前缀；scheme 统一小写。空串原样返回 */
    static String normalize(String v) {
        String s = v.trim();
        if (s.isEmpty()) return "";
        if (!s.matches("(?i)^[a-z][a-z0-9+.-]*://.*")) {
            s = "http://" + s;
        }
        int schemeEnd = s.indexOf("://");
        return s.substring(0, schemeEnd).toLowerCase(Locale.ROOT) + s.substring(schemeEnd);
    }

    /** 解析 http(s)://host[:port]；端口缺省 http=80/https=443；主机 createUnresolved 延迟解析，适应代理地址变动 */
    private static InetSocketAddress parse(String v) {
        try {
            URI uri = URI.create(v);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            String host = uri.getHost();
            if (host == null || host.isBlank()) return null;
            int port = uri.getPort();
            if (port == -1) port = scheme.equals("https") ? 443 : 80;
            if (port < 1 || port > 65535) return null;
            return InetSocketAddress.createUnresolved(host, port);
        } catch (Exception e) {
            return null;
        }
    }

    /** 本机回环/内网/链路本地/单标签主机名绕过代理：代理不接管内部流量 */
    private static boolean bypass(URI uri) {
        String host = uri.getHost();
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || !h.contains(".")) return true;
        String bare = h.startsWith("[") && h.contains("]") ? h.substring(1, h.indexOf(']')) : h;
        if (bare.contains(":")) {
            // IPv6：回环 ::1、链路本地 fe80::/10、唯一本地 fc00::/7
            return bare.startsWith("::1") || bare.matches("^fe[89ab].*") || bare.matches("^f[cd].*");
        }
        if (bare.startsWith("127.") || bare.startsWith("10.") || bare.startsWith("192.168.")
                || bare.startsWith("169.254.")) {
            return true;
        }
        if (bare.startsWith("172.")) {
            try {
                int second = Integer.parseInt(bare.substring(4).split("\\.")[0]);
                if (second >= 16 && second <= 31) return true;
            } catch (NumberFormatException ignored) {
                // 非内网段格式，按公网处理
            }
        }
        return false;
    }
}
