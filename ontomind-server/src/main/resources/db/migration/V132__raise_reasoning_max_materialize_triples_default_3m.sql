-- V132: 推理物化模型规模上限默认值 200 万 → 300 万
-- 根因：test线损 实例库规则相关投影 2048004 条，超 200 万上限导致 SWRL 物化被整体跳过（推断 0）。
-- 超大库物化已改为流式分块（投影元数据化 + 单遍扫描按 subject 分块）：
-- 本 max-materialize 值是「全库是否走流式分块的阈值」，不是块上限；流式块上限另取 maxTriplesPerBatch(40万)，
-- 因 OxiRS 单次 gRPC 请求受 OXIRS_MAX_BASE_TRIPLES(160万) + 64MB frame 双限，块 >40万 无法单发。内存 O(块大小)。
-- 仅更新仍为旧默认值 2000000 的行，避免覆盖后台手动调整过的值（参考 V131）
UPDATE tm_system_config
SET config_value = '3000000',
    description = '推理物化模型规模上限（三元组数，默认 3000000）：超过则改走规则相关投影的增量推理，避免整库进内存 OOM'
WHERE config_key = 'reasoning.max-materialize-triples'
  AND config_value = '2000000';
