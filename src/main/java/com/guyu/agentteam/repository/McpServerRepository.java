package com.guyu.agentteam.repository;

import com.guyu.agentteam.entity.McpServer;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface McpServerRepository extends JpaRepository<McpServer, String> {

    List<McpServer> findByOrderByNameAsc();

    List<McpServer> findByEnabledTrue();
}
