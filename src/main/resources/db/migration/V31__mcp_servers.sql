-- MCP 服务器接入：stdio（本地命令）/ sse / streamable_http（远程端点）；
-- args 为 JSON 数组，env / headers 为 JSON 对象（含令牌，DPAPI 加密存储）
CREATE TABLE mcp_servers (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    transport TEXT NOT NULL,
    command TEXT,
    args TEXT,
    env TEXT,
    url TEXT,
    headers TEXT,
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at INTEGER,
    updated_at INTEGER
);
