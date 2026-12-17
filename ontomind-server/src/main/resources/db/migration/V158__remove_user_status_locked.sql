-- V158: 移除用户状态 LOCKED（与 DISABLED 语义重复，均表示禁止登录），存量 LOCKED 归并为 DISABLED。
-- 对应后端 UserStatus 枚举删除 LOCKED、前端用户管理状态选项删除「锁定」。

UPDATE tm_user SET status = 'DISABLED' WHERE status = 'LOCKED';
