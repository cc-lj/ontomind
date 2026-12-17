-- V174: 流水线异步作业 owner + 心跳（多活/主备下安全收尾）
--
-- 背景：作业状态只在内存，进程退出后无法区分「本节点/本机重启的孤儿」与「其它节点仍在执行的作业」。
-- 启动清理若无条件把非终态作业置 failed，多活时会误杀别的节点正在跑的作业。
-- 现在作业登记时记录 owner_node（主机/ Pod）与 owner_instance（进程实例 ID），运行期间 30s 续心跳；
-- 收尾规则改为：本机上一进程的作业立即失败、心跳超时的作业判失败、其它节点心跳正常的作业保持执行中。

ALTER TABLE tm_pipeline_async_job ADD COLUMN IF NOT EXISTS owner_node VARCHAR(128);
ALTER TABLE tm_pipeline_async_job ADD COLUMN IF NOT EXISTS owner_instance VARCHAR(64);
ALTER TABLE tm_pipeline_async_job ADD COLUMN IF NOT EXISTS heartbeat_at TIMESTAMP;

CREATE INDEX IF NOT EXISTS idx_pp_aj_owner ON tm_pipeline_async_job(owner_node, owner_instance);
CREATE INDEX IF NOT EXISTS idx_pp_aj_heartbeat ON tm_pipeline_async_job(status, heartbeat_at);
