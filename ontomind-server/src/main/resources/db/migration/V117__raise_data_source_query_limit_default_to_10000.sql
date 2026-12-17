-- V117: 修正外部数据源明细查询 LIMIT 的存量默认值 1000 → 10000。
-- 根因：V115 早期版本曾以 1000 写入这两个配置项，后改成 10000；已执行旧版 V115 的环境
-- 因 V115 用 INSERT ... ON CONFLICT (config_key) DO NOTHING，重跑不会覆盖存量行，值仍停留在 1000，
-- 与 V115 最终版、代码默认值（SystemConfigService 10000）、前端提示「默认 10000」不一致。
-- 只更新仍停留在旧值 1000 的行，用户手工改过的值不受影响（同 V113/V114 的写法）。
UPDATE tm_system_config SET config_value = '10000'
WHERE config_key IN ('agent.chat.data-source-query-limit', 'agent.dots.data-source-query-limit')
  AND config_value = '1000';
