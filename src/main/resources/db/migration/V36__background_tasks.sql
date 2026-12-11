-- V36：后台任务：智能体把长命令/永不退出命令放到会话后台运行，结束后自动唤醒汇报
CREATE TABLE background_tasks (
    id              TEXT PRIMARY KEY,
    conversation_id TEXT NOT NULL,
    agent_id        TEXT NOT NULL,
    command         TEXT NOT NULL,
    description     TEXT,
    pid             INTEGER,
    status          TEXT NOT NULL DEFAULT 'running',
    exit_code       INTEGER,
    started_at      INTEGER NOT NULL,
    ended_at        INTEGER,
    output_path     TEXT,
    output_bytes    INTEGER,
    output_truncated INTEGER NOT NULL DEFAULT 0,
    wake_status     TEXT NOT NULL DEFAULT 'none'
);

CREATE INDEX idx_background_tasks_conversation ON background_tasks(conversation_id);
CREATE INDEX idx_background_tasks_status ON background_tasks(status);
