-- V136: 模型「最大输出 Token」默认值 16384 → 131072（128K）。
-- 背景：本体智能体进程池路径此前漏传 max_tokens，导致「最大输出 Token」配置在 pool 路径失效；
-- 修复透传后，旧默认 16384 会让未单独配置的模型输出在 ~1.6 万 token 处被截断（中文约 1 字/token）。
-- 抬到 128K：贴近 Qwen 原生上限（131072）/ GLM 128K，DeepSeek-V4（384K）等更高上限模型仍可在
-- 「模型管理 → 编辑模型 → 最大输出 Token」单独调大。
-- 仅更新仍为旧默认值（4096/16384）的记录，避免覆盖后台手动调过的值；NULL 保持不动（=跟随模型原生输出上限）。
UPDATE tm_model_config SET max_tokens = 131072 WHERE max_tokens IN (4096, 16384);
ALTER TABLE tm_model_config ALTER COLUMN max_tokens SET DEFAULT 131072;
