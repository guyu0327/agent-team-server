-- 任务线程预览与消息区总览口径对齐：预览只指向带任务归属的消息。
-- 旧版落库的错误提示等无主消息（task_id 为空）对任务页永远不可见，
-- 但删除任务归档消息时线程预览可能被重指到它们，造成
-- 「列表显示回复失败、点进任务却空白」的自相矛盾观感。
-- 这里对未归档的单聊任务线程按「最新一条带归属消息」重算预览，无则清空（幂等）。
UPDATE conversations
SET last_message = '',
    last_message_at = NULL
WHERE category = 'task'
  AND type = 'single'
  AND archived_at IS NULL
  AND NOT EXISTS (
    SELECT 1 FROM messages m
    WHERE m.conversation_id = conversations.id AND m.task_id IS NOT NULL
  );

UPDATE conversations
SET last_message = (
        SELECT m.content FROM messages m
        WHERE m.conversation_id = conversations.id AND m.task_id IS NOT NULL
        ORDER BY m.created_at DESC, m.id DESC
        LIMIT 1
    ),
    last_message_at = (
        SELECT m.created_at FROM messages m
        WHERE m.conversation_id = conversations.id AND m.task_id IS NOT NULL
        ORDER BY m.created_at DESC, m.id DESC
        LIMIT 1
    )
WHERE category = 'task'
  AND type = 'single'
  AND archived_at IS NULL
  AND EXISTS (
    SELECT 1 FROM messages m
    WHERE m.conversation_id = conversations.id AND m.task_id IS NOT NULL
  );
