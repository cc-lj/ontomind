-- V92: 放宽决策工具名与 notebook 工程 ID 列长度，修复系统生成的工具名 / notebook 文件夹名
--       超过 varchar(64) 导致 PG 写库被拒回滚（表现为决策上报静默失败 + 容器日志告警刷屏）
ALTER TABLE tm_decision ALTER COLUMN tool_name TYPE VARCHAR(255);
ALTER TABLE tm_notebook_git_info ALTER COLUMN notebook_id TYPE VARCHAR(255);
