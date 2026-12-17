-- V163: 数据策略 action 从 READ 扩展到 READ,WRITE,DELETE，使 DENY/ALLOW 谓词级约束同步覆盖写/删路径。
-- 此前前端把 PREDICATE 数据策略硬编码为 action='READ'，写/删路径的 checkUpdatePredicates 因 matchesAction('READ', WRITE/DELETE)
-- 恒 false 而形同虚设：被「隐藏」的谓词仍可被写/删。此处把存量 PREDICATE 策略的 action 补齐为全数据动作。
UPDATE iam_policy
SET action = 'READ,WRITE,DELETE'
WHERE resource_type = 'PREDICATE' AND action = 'READ';
