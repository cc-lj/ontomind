-- V155: 默认策略动作统一为 READ —— 数据策略已收敛为「只作用于读」（隐藏数据=读不到），不再有数据权限维度
UPDATE iam_policy
SET action = 'READ'
WHERE id = 'seed-default-policy';
