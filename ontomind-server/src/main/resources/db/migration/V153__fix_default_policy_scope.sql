-- V153: 默认策略作用域改为「实例级 + 通配」——数据策略统一按实例库配置后，默认策略不再用组织作用域。
-- scope_id='*' 表示「全部实例库」，前端显示「全部实例库」；同时补齐动作（读/写/删/管理）。
UPDATE iam_policy
SET scope_type = 'INSTANCE',
    scope_id = '*',
    action = 'READ,WRITE,DELETE,ADMIN'
WHERE id = 'seed-default-policy';
