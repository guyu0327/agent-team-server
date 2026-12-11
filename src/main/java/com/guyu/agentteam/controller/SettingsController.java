package com.guyu.agentteam.controller;

import com.guyu.agentteam.common.ApiException;
import com.guyu.agentteam.common.SqlitePaths;
import com.guyu.agentteam.dto.AnySearchConfigDto;
import com.guyu.agentteam.dto.AnySearchStatusDto;
import com.guyu.agentteam.dto.AsrStreamStatusDto;
import com.guyu.agentteam.dto.BrowserSettingsDto;
import com.guyu.agentteam.dto.BrowserSettingsRequest;
import com.guyu.agentteam.dto.ContextCompressionDto;
import com.guyu.agentteam.dto.ContextCompressionRequest;
import com.guyu.agentteam.dto.CoordinationLimitsDto;
import com.guyu.agentteam.dto.CoordinationLimitsRequest;
import com.guyu.agentteam.dto.OutboundProxyDto;
import com.guyu.agentteam.dto.WorkspaceSettingsDto;
import com.guyu.agentteam.dto.WorkspaceSettingsRequest;
import com.guyu.agentteam.dto.XfyunAsrConfigDto;
import com.guyu.agentteam.service.AnySearchService;
import com.guyu.agentteam.service.OutboundProxyService;
import com.guyu.agentteam.service.AsrStreamService;
import com.guyu.agentteam.service.BrowserService;
import com.guyu.agentteam.service.BrowserSettingsService;
import com.guyu.agentteam.service.ContextCompressionService;
import com.guyu.agentteam.service.CoordinationLimitsService;
import com.guyu.agentteam.service.SettingsStore;
import com.guyu.agentteam.service.tool.WorkspaceFileTools;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final WorkspaceFileTools workspace;
    private final AsrStreamService asrStream;
    private final AnySearchService anySearch;
    private final CoordinationLimitsService coordinationLimits;
    private final ContextCompressionService compression;
    private final BrowserSettingsService browserSettings;
    private final BrowserService browserService;
    private final OutboundProxyService outboundProxy;
    private final DataSource dataSource;
    private final Environment env;
    private final SettingsStore settingsStore;

    public SettingsController(WorkspaceFileTools workspace, AsrStreamService asrStream,
                              AnySearchService anySearch,
                              CoordinationLimitsService coordinationLimits,
                              ContextCompressionService compression,
                              BrowserSettingsService browserSettings, BrowserService browserService,
                              OutboundProxyService outboundProxy,
                              DataSource dataSource, Environment env, SettingsStore settingsStore) {
        this.workspace = workspace;
        this.asrStream = asrStream;
        this.anySearch = anySearch;
        this.coordinationLimits = coordinationLimits;
        this.compression = compression;
        this.browserSettings = browserSettings;
        this.browserService = browserService;
        this.outboundProxy = outboundProxy;
        this.dataSource = dataSource;
        this.env = env;
        this.settingsStore = settingsStore;
    }

    @GetMapping("/workspace")
    public WorkspaceSettingsDto workspace() {
        return new WorkspaceSettingsDto(workspace.primaryRoot(), workspace.extraRoots());
    }

    /** 界面语言（zh/en）：智能体的回复语言跟随此设置（由系统提示注入实现） */
    @GetMapping("/language")
    public java.util.Map<String, String> language() {
        String lang = settingsStore.read("app.language");
        return java.util.Map.of("language", "en".equals(lang) ? "en" : "zh");
    }

    @PutMapping("/language")
    public java.util.Map<String, String> setLanguage(@RequestBody java.util.Map<String, String> body) {
        String lang = "en".equals(body == null ? null : body.get("language")) ? "en" : "zh";
        settingsStore.write("app.language", lang);
        return java.util.Map.of("language", lang);
    }

    /** 主工作区迁移进度（改目录迁移走后台线程，前端轮询直到 done/failed） */
    @GetMapping("/workspace/migrate")
    public WorkspaceFileTools.MigrateProgress migrateProgress() {
        return workspace.migrateProgress();
    }

    @PutMapping("/workspace")
    public WorkspaceSettingsDto updateWorkspace(@RequestBody WorkspaceSettingsRequest req) {
        workspace.updateSandbox(req.root(), req.extraDirs(), req.migrate());
        return new WorkspaceSettingsDto(workspace.primaryRoot(), workspace.extraRoots());
    }

    @GetMapping("/asr-stream")
    public AsrStreamStatusDto asrStream() {
        return asrStream.status();
    }

    @PutMapping("/asr-stream")
    public AsrStreamStatusDto updateAsrStream(@RequestBody XfyunAsrConfigDto req) {
        return asrStream.saveConfig(req);
    }

    @GetMapping("/anysearch")
    public AnySearchStatusDto anySearch() {
        return anySearch.status();
    }

    @PutMapping("/anysearch")
    public AnySearchStatusDto updateAnySearch(@RequestBody AnySearchConfigDto req) {
        return anySearch.save(req);
    }

    /** 清除 Key 恢复匿名模式：单字段配置「留空=保持不变」，清除需要独立动词 */
    @DeleteMapping("/anysearch")
    public AnySearchStatusDto clearAnySearch() {
        return anySearch.clear();
    }

    /** 网络代理：直接连接/跟随系统/手动配置三选一，保存即时生效 */
    @GetMapping("/outbound-proxy")
    public OutboundProxyDto outboundProxy() {
        return outboundProxy.status();
    }

    @PutMapping("/outbound-proxy")
    public OutboundProxyDto updateOutboundProxy(@RequestBody OutboundProxyDto req) {
        return outboundProxy.save(req == null ? null : req.mode(), req == null ? null : req.address());
    }

    @GetMapping("/coordination")
    public CoordinationLimitsDto coordination() {
        var l = coordinationLimits.load();
        return new CoordinationLimitsDto(l.overallMinutes(), l.memberMinutes(), l.idleMinutes());
    }

    @PutMapping("/coordination")
    public CoordinationLimitsDto updateCoordination(@RequestBody CoordinationLimitsRequest req) {
        return coordinationLimits.save(req.overallMinutes(), req.memberMinutes(), req.idleMinutes());
    }

    @GetMapping("/context-compression")
    public ContextCompressionDto contextCompression() {
        return compression.get();
    }

    @PutMapping("/context-compression")
    public ContextCompressionDto updateContextCompression(@RequestBody ContextCompressionRequest req) {
        return compression.save(req.enabled(), req.budgetChars());
    }

    /** 无头/围观与登录态设置：无头变更后立即关掉当前浏览器，下一次浏览器操作按新模式重开（白名单/登录态变更不影响运行中的浏览器） */
    @GetMapping("/browser")
    public BrowserSettingsDto browser() {
        return BrowserSettingsDto.from(browserSettings.load());
    }

    @PutMapping("/browser")
    public BrowserSettingsDto updateBrowser(@RequestBody BrowserSettingsRequest req) {
        BrowserSettingsService.BrowserSettings before = browserSettings.load();
        boolean headlessChanged = before.headless() != req.headless();
        BrowserSettingsDto dto = BrowserSettingsDto.from(
                browserSettings.save(req.headless(), req.persistLogin(), req.whitelist()));
        if (headlessChanged) {
            browserService.onSettingsChanged();
        }
        if (before.persistLogin() && !req.persistLogin()) {
            browserService.clearStoredLoginState();
        }
        return dto;
    }

    /**
     * 数据库快照导出：VACUUM INTO 生成一致性热备份后整文件返回。
     * 快照文件先写在库文件同目录，返回后即删。
     */
    @GetMapping("/backup/database")
    public ResponseEntity<byte[]> backupDatabase() throws IOException, SQLException {
        // 经 SqlitePaths 统一解析（剥 query 参数）：url 带参数时这里曾把参数当文件名导致快照导错路径
        Path dbPath = SqlitePaths.dbFile(env.getProperty("spring.datasource.url", ""));
        if (dbPath == null) {
            throw new ApiException(400, "当前数据源不是 SQLite，无法导出数据库快照");
        }
        Path snapshot = dbPath.resolveSibling("agent_team_backup_" + System.nanoTime() + ".tmp");
        try {
            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                st.execute("VACUUM INTO '" + snapshot.toString().replace("'", "''") + "'");
            }
            if (!Files.exists(snapshot)) {
                throw new ApiException(500, "数据库快照生成失败");
            }
            String filename = "agent-team-backup-"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".db";
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(Files.readAllBytes(snapshot));
        } finally {
            Files.deleteIfExists(snapshot);
        }
    }
}
