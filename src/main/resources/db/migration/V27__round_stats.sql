-- 回合统计：每轮回复（用户触发→done）的耗时/工具调用/被拒审批等汇总，
-- done 事件实时携带，历史详情按 last_message_id 挂到对应轮次末尾
CREATE TABLE IF NOT EXISTS round_stats (
    id TEXT PRIMARY KEY,
    conversation_id TEXT NOT NULL,
    last_message_id TEXT,
    start_at INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL,
    tool_calls INTEGER NOT NULL DEFAULT 0,
    denied_ops INTEGER NOT NULL DEFAULT 0,
    responders TEXT,
    end_reason TEXT NOT NULL,
    trigger TEXT,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_round_stats_conv ON round_stats(conversation_id, start_at);
