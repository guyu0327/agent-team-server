package com.guyu.agentteam.repository;

import com.guyu.agentteam.entity.BackgroundTask;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface BackgroundTaskRepository extends JpaRepository<BackgroundTask, String> {

    List<BackgroundTask> findByConversationIdOrderByStartedAtDesc(String conversationId);

    List<BackgroundTask> findByStatus(String status);

    List<BackgroundTask> findByConversationIdAndStatus(String conversationId, String status);

    List<BackgroundTask> findByConversationIdInAndStatus(Collection<String> conversationIds, String status);
}
