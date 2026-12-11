-- V37：上下文指示实测锚点：会话最近一次模型调用的真实注入 token 数（provider usage.prompt_tokens）。
-- 非空时上下文指示条与压缩触发线以实测值为准（估算只作新会话兜底），压缩成功后清零重测
ALTER TABLE conversations ADD COLUMN last_context_tokens INTEGER;
