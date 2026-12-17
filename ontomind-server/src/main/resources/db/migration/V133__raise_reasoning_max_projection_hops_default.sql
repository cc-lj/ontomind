-- V133: 增量推理投影跨主语对象属性链最大扩展跳数默认值 1 → 2
-- 根因：线损诊断类规则存在「Station → hasStationArchive → recordsCustomer」两跳对象属性链，
-- 跳数 1 只覆盖一跳，第二跳实例（档案/用户/事件）不在投影内，依赖它们的 SWRL 规则漏推（0 bindings）。
-- 仅更新仍为旧默认值 1 的行，避免覆盖后台手动调整过的值。
UPDATE tm_system_config
SET config_value = '2',
    description = '增量推理投影跨主语对象属性链最大扩展跳数（默认 2）：0=不扩展邻居，1=覆盖一跳 join，2=覆盖两跳链。每多一跳多一次全库流式扫描，大库跳数过大会变慢，上限 5'
WHERE config_key = 'reasoning.max-projection-hops'
  AND config_value = '1';
