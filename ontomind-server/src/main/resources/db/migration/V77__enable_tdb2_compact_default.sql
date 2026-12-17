-- V77: TDB2 定时压缩整理（compact）默认开启
-- 根因：无定时 compact 时 copy-on-write 废页持续堆积（Data-NNNN 曾滚到 60G/35G），
-- 需每天自动离线 compact 回收；V76 默认关闭，此处把已落库的开关翻为开启，
-- 管理员仍可在「系统管理 → 系统配置」里手动关闭。
UPDATE tm_system_config SET config_value = 'true'
WHERE config_key = 'tdb2.compact.enabled' AND config_value = 'false';
