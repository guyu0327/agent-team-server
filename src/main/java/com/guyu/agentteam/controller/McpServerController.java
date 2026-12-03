package com.guyu.agentteam.controller;

import com.guyu.agentteam.dto.McpServerDto;
import com.guyu.agentteam.dto.McpServerUpsertRequest;
import com.guyu.agentteam.service.McpServerService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** MCP 服务器管理：配置 CRUD + 手动重连；连接实时状态并入列表返回 */
@RestController
@RequestMapping("/api/mcp/servers")
public class McpServerController {

    private final McpServerService service;

    public McpServerController(McpServerService service) {
        this.service = service;
    }

    @GetMapping
    public List<McpServerDto> list() {
        return service.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public McpServerDto create(@RequestBody McpServerUpsertRequest req) {
        return service.create(req);
    }

    @PutMapping("/{id}")
    public McpServerDto update(@PathVariable String id, @RequestBody McpServerUpsertRequest req) {
        return service.update(id, req);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        service.delete(id);
    }

    @PostMapping("/{id}/reconnect")
    public McpServerDto reconnect(@PathVariable String id) {
        return service.reconnect(id);
    }
}
