-- 会话分叉：新会话记录来源会话（列表打「分叉」标签、详情页可跳回原会话）
ALTER TABLE conversations ADD COLUMN forked_from TEXT;
