-- 会话工作区（群聊）：可为单个群聊指定专属工作区目录，文件工具/命令执行的相对路径基准
-- 与沙箱首根随之切换；NULL 按全局主工作区处理。目录由用户在界面显式选择，应用代为创建。
-- 与 model_name 同语义的会话级覆盖字段：回复进行中切换同样受回合末整行保存的快照回写窗口。
ALTER TABLE conversations ADD COLUMN workspace TEXT;
