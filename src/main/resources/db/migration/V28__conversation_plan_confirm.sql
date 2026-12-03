-- 任务计划确认：开启时编排协作（create_team/delegate）前必须先提交计划经用户批准
ALTER TABLE conversations ADD COLUMN plan_confirm INTEGER NOT NULL DEFAULT 1;
