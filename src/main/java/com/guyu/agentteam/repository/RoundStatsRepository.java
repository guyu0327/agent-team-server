package com.guyu.agentteam.repository;

import com.guyu.agentteam.entity.RoundStats;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface RoundStatsRepository extends JpaRepository<RoundStats, String> {

    List<RoundStats> findByConversationIdOrderByStartAtDesc(String conversationId);
}
