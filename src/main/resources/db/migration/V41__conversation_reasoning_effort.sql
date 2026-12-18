-- 会话级推理强度切换（单聊）：与 model_name 同语义——只作用于本会话主回复模型，
-- NULL/空白按预设档位处理；回复进行中不可切换（回合末整行保存会回写回合初快照）
ALTER TABLE conversations ADD COLUMN reasoning_effort TEXT;
