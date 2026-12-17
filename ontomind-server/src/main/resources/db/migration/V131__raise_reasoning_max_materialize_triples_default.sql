-- V131: 推理物化模型规模上限默认值 100 万 → 200 万（对应 8GB 堆，参考 V128）
-- 仅更新仍为旧默认值 1000000 的行，避免覆盖后台手动调整过的值
UPDATE tm_system_config
SET config_value = '2000000',
    description = '推理物化模型规模上限（三元组数，默认 2000000）：超过则改走规则相关投影的增量推理，避免整库进内存 OOM'
WHERE config_key = 'reasoning.max-materialize-triples'
  AND config_value = '1000000';
