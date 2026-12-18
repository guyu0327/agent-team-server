package com.guyu.agentteam.repository;

import com.guyu.agentteam.entity.Conversation;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ConversationRepository extends JpaRepository<Conversation, String> {

    List<Conversation> findByUserIdAndCategoryAndArchivedAtIsNullOrderByPinnedDescLastMessageAtDesc(
            String userId, String category);

    List<Conversation> findByUserIdAndTypeAndCategoryAndArchivedAtIsNull(
            String userId, String type, String category);

    List<Conversation> findByUserIdAndCategoryAndArchivedAtIsNotNullOrderByArchivedAtDesc(
            String userId, String category);

    List<Conversation> findByUserIdAndArchivedAtIsNotNullOrderByArchivedAtDesc(String userId);

    List<Conversation> findByUserIdAndCategoryAndArchivedAtIsNullOrderByLastMessageAtDesc(
            String userId, String category);

    /** 同源分支列表：分叉标号取未占用最小序号用（删除过的号要能复用，不能按计数递增） */
    List<Conversation> findByForkedFrom(String forkedFrom);

    /** 早期分叉无层级标号：启动补齐用 */
    List<Conversation> findByForkedFromIsNotNullAndForkLabelIsNullOrderByCreatedAtAsc();

    /** 绑定了会话工作区的群聊：项目技能分组（工作区 → 群名）与项目级指令/技能展示用 */
    List<Conversation> findByWorkspaceIsNotNull();
}
