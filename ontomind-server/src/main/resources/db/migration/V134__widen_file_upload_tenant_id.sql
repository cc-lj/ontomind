-- V134: 放宽 tm_file_upload.tenant_id 列长度，修复「Agent 生成文件登记」把文件夹路径存进
-- tenant_id 时超长被 PG 拒绝（varchar(36) 只能装 UUID，而路径形如
-- /agent-skills/{username_key}/{skill_name} 远超 36 字符）。
-- 表现：上传 Hermes 技能时 POST /file-uploads/register 报 409「数据已存在（名称重复）」，
--       实际根因是 "value too long for type character varying(36)"，登记事务回滚导致
--       「非结构化数据管理」看不到已上传的技能文件。
-- 说明：tenant_id 在本系统的「生成文件登记 / 普通文件上传」链路中兼作目录导航路径使用，
--       与 tm_folder.path 同语义，故对齐到 varchar(500)。
ALTER TABLE tm_file_upload ALTER COLUMN tenant_id TYPE VARCHAR(500);
