-- V112: 修复列名匹配发现「通用列名正则」默认值 time_?[0-9]{1,2} 里 {1,2} 含逗号，
-- 与 CSV 分隔逗号冲突被 splitCsv 劈成非法正则（time_?[0-9]{1 和 2}），导致 time_00~time_23
-- 时间点列从未被排除。改用逗号无关的 + 量词（time_?[0-9]+），语义等价且更通用（任意位数）。
UPDATE tm_system_config
SET config_value = 'time_?[0-9]+'
WHERE config_key = 'discovery.column-match.generic-column-patterns'
  AND config_value = 'time_?[0-9]{1,2}';
