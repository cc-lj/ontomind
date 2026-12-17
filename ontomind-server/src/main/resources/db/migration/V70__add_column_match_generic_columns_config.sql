-- V70: 列名匹配发现——通用列名黑名单（可后台调整，避免硬编码在 Java 代码中）
-- generic-columns: 逗号分隔的精确列名（小写），这些列永不作关联键
-- generic-column-patterns: 逗号分隔的正则（整串匹配），匹配即排除
-- 注意：id/name 这类「可能是合法外键」的列**不**在黑名单里——它们是否关联
-- 交由主键门控（只有一侧是主键才成关系）判定，避免同名通用列误配。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('discovery.column-match.generic-columns',
 'description,created_at,updated_at,create_time,update_time,status,type,remark,note,comment,memo,seq,sn,serial,idx,order_no,sort_no,data_date,date,day,month,year,period,stat_date,stat_time,biz_date,hour,minute',
 '列名匹配发现：通用列名黑名单（逗号分隔小写列名，永不作关联键；id/name 可能是合法外键，不在此列）'),
('discovery.column-match.generic-column-patterns',
 'time_?[0-9]{1,2}',
 '列名匹配发现：通用列名正则（逗号分隔，整串匹配即排除，如 time_?[0-9]{1,2} 覆盖 time_00~time_23）')
ON CONFLICT (config_key) DO NOTHING;
