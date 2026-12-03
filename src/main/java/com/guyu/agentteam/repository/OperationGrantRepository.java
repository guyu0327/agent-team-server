package com.guyu.agentteam.repository;

import com.guyu.agentteam.entity.OperationGrant;
import com.guyu.agentteam.entity.OperationGrantId;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OperationGrantRepository extends JpaRepository<OperationGrant, OperationGrantId> {

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("delete from OperationGrant g where g.opType in :types")
    int deleteByOpTypeIn(@org.springframework.data.repository.query.Param("types") java.util.List<String> types);

    /** 删除某类授权的全部记录（删除 MCP 服务器时清理其动态授权 mcp_<serverId> 孤儿） */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("delete from OperationGrant g where g.opType = :opType")
    int deleteByOpType(@org.springframework.data.repository.query.Param("opType") String opType);

    void deleteByConversationId(String conversationId);

    List<OperationGrant> findByConversationIdOrderByGrantedAtAsc(String conversationId);

    void deleteByConversationIdAndOpType(String conversationId, String opType);
}
