-- 会话标题用户自定义标记：true=用户改过名或手动生成过，自动命名不再覆盖
ALTER TABLE conversations ADD COLUMN title_custom BOOLEAN NOT NULL DEFAULT 0;
