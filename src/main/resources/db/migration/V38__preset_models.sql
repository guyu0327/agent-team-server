-- 预设从「单模型」升级为「供应商连接 + 有序模型列表」：新增 models 列存 JSON 数组，
-- 第一个为默认调用模型；旧数据的 name 本身就是模型 ID，回填为单元素列表无损迁移
ALTER TABLE model_presets ADD COLUMN models TEXT;
UPDATE model_presets SET models = '["' || REPLACE(name, '"', '') || '"]' WHERE models IS NULL OR models = '';
