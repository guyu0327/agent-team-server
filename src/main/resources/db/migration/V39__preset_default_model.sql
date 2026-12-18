-- 预设新增默认模型字段：默认不再约定为列表第一个，由用户点选；
-- 旧数据 NULL 时实体回落「列表第一个」兜底，语义无损
ALTER TABLE model_presets ADD COLUMN default_model TEXT;
