-- 1) 存量同名文件去重（大小写不敏感，兼容根目录 default / / 别名）：
--    同一目录下 original_filename 忽略大小写重复时，保留最早创建的一条，其余按 `名称_序号.扩展名` 重命名。
--    （V179 已处理过大小写完全相同的重复；本脚本补齐大小写不同及根目录别名间的重复。）
-- 2) 存量文件与同级文件夹同名冲突：文件自动追加序号重命名（与新建/重命名时的互斥校验口径一致）。
-- 3) 建立函数唯一索引兜底并发上传竞态：对（规范化目录 + 小写文件名）的 md5 建唯一索引，
--    避免 (tenant_id, original_filename) 双 500 长度组合索引触发行宽上限。

DO $$
DECLARE
    rec RECORD;
    base_name TEXT;
    ext_name TEXT;
    candidate TEXT;
    seq INT;
    dir_path TEXT;
BEGIN
    -- ---------- 1) 文件之间同名（大小写不敏感 + 根目录别名归一） ----------
    FOR rec IN
        SELECT id, original_filename, norm_tenant
        FROM (
            SELECT id,
                   original_filename,
                   CASE WHEN tenant_id IS NULL OR tenant_id IN ('', '/', 'default')
                        THEN 'default' ELSE tenant_id END AS norm_tenant,
                   ROW_NUMBER() OVER (
                       PARTITION BY (CASE WHEN tenant_id IS NULL OR tenant_id IN ('', '/', 'default')
                                          THEN 'default' ELSE tenant_id END),
                                    LOWER(original_filename)
                       ORDER BY created_at NULLS FIRST, id
                   ) AS rn
            FROM tm_file_upload
            WHERE original_filename IS NOT NULL
              AND original_filename <> ''
        ) t
        WHERE rn > 1
        ORDER BY norm_tenant, LOWER(original_filename), rn
    LOOP
        IF POSITION('.' IN rec.original_filename) > 1 THEN
            ext_name := SUBSTRING(rec.original_filename FROM '(\.[^.]*)$');
            base_name := LEFT(rec.original_filename, CHAR_LENGTH(rec.original_filename) - CHAR_LENGTH(ext_name));
        ELSE
            ext_name := '';
            base_name := rec.original_filename;
        END IF;
        dir_path := CASE WHEN rec.norm_tenant = 'default' THEN '' ELSE rec.norm_tenant END;

        seq := 1;
        LOOP
            candidate := LEFT(base_name, GREATEST(1, 500 - CHAR_LENGTH(ext_name) - CHAR_LENGTH('_' || seq)))
                         || '_' || seq || ext_name;
            EXIT WHEN NOT EXISTS (
                SELECT 1 FROM tm_file_upload
                WHERE (CASE WHEN tenant_id IS NULL OR tenant_id IN ('', '/', 'default')
                            THEN 'default' ELSE tenant_id END) = rec.norm_tenant
                  AND LOWER(original_filename) = LOWER(candidate)
                  AND id <> rec.id
            ) AND NOT EXISTS (
                SELECT 1 FROM tm_folder fo
                WHERE LOWER(fo.path) = LOWER(dir_path || '/' || candidate)
            );
            seq := seq + 1;
        END LOOP;

        UPDATE tm_file_upload
        SET original_filename = candidate,
            updated_at = NOW()
        WHERE id = rec.id;
    END LOOP;

    -- ---------- 2) 文件与同级文件夹同名（大小写不敏感） ----------
    FOR rec IN
        SELECT f.id, f.original_filename, f.norm_tenant
        FROM (
            SELECT f.id,
                   f.original_filename,
                   CASE WHEN f.tenant_id IS NULL OR f.tenant_id IN ('', '/', 'default')
                        THEN 'default' ELSE f.tenant_id END AS norm_tenant
            FROM tm_file_upload f
            WHERE f.original_filename IS NOT NULL
              AND f.original_filename <> ''
              AND EXISTS (
                  SELECT 1 FROM tm_folder fo
                  WHERE LOWER(fo.path) = LOWER(
                      (CASE WHEN f.tenant_id IS NULL OR f.tenant_id IN ('', '/', 'default')
                            THEN '' ELSE f.tenant_id END)
                      || '/' || f.original_filename)
              )
        ) f
        ORDER BY f.norm_tenant, LOWER(f.original_filename), f.id
    LOOP
        IF POSITION('.' IN rec.original_filename) > 1 THEN
            ext_name := SUBSTRING(rec.original_filename FROM '(\.[^.]*)$');
            base_name := LEFT(rec.original_filename, CHAR_LENGTH(rec.original_filename) - CHAR_LENGTH(ext_name));
        ELSE
            ext_name := '';
            base_name := rec.original_filename;
        END IF;
        dir_path := CASE WHEN rec.norm_tenant = 'default' THEN '' ELSE rec.norm_tenant END;

        seq := 1;
        LOOP
            candidate := LEFT(base_name, GREATEST(1, 500 - CHAR_LENGTH(ext_name) - CHAR_LENGTH('_' || seq)))
                         || '_' || seq || ext_name;
            EXIT WHEN NOT EXISTS (
                SELECT 1 FROM tm_file_upload
                WHERE (CASE WHEN tenant_id IS NULL OR tenant_id IN ('', '/', 'default')
                            THEN 'default' ELSE tenant_id END) = rec.norm_tenant
                  AND LOWER(original_filename) = LOWER(candidate)
                  AND id <> rec.id
            ) AND NOT EXISTS (
                SELECT 1 FROM tm_folder fo
                WHERE LOWER(fo.path) = LOWER(dir_path || '/' || candidate)
            );
            seq := seq + 1;
        END LOOP;

        UPDATE tm_file_upload
        SET original_filename = candidate,
            updated_at = NOW()
        WHERE id = rec.id;
    END LOOP;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS uq_tm_file_upload_tenant_lower_name
ON tm_file_upload (
    md5(
        (CASE WHEN tenant_id IS NULL OR tenant_id IN ('', '/', 'default')
              THEN 'default' ELSE tenant_id END)
        || chr(1) || lower(original_filename)
    )
);
