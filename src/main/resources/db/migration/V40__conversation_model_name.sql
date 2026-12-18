-- 会话级模型切换：单聊可在消息页输入区点选预设内任一模型作本会话的回复模型；
-- NULL 按预设默认模型处理（回落语义与 default_model 一致）。群聊/通道会话不开放切换。
ALTER TABLE conversations ADD COLUMN model_name TEXT;
