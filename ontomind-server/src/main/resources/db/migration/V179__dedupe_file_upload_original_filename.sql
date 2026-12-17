-- 存量同名文件去重：同一目录（tenant_id 即目录路径）下存在多个 original_filename 相同的记录时，
-- 保留最早创建的一条原名，其余按 `名称_序号.扩展名` 依次重命名（序号从 1 开始，自动跳过已占用名称）。
-- 仅修改展示文件名 original_filename，物理对象由 storage_path 定位，不受影响。

DO $$
DECLARE
    rec RECORD;
    base_name TEXT;
    ext_name TEXT;
    candidate TEXT;
    seq INT;
BEGIN
    FOR rec IN
        SELECT id, tenant_id, original_filename
        FROM (
            SELECT id,
                   tenant_id,
                   original_filename,
                   ROW_NUMBER() OVER (
                       PARTITION BY tenant_id, original_filename
                       ORDER BY created_at NULLS FIRST, id
                   ) AS rn
            FROM tm_file_upload
            WHERE original_filename IS NOT NULL
              AND original_filename <> ''
        ) t
        WHERE rn > 1
        ORDER BY tenant_id, original_filename, rn
    LOOP
        -- 拆分为主名 + 扩展名（与后端一致：最后一个点，且不在首位）
        IF POSITION('.' IN rec.original_filename) > 1 THEN
            ext_name := SUBSTRING(rec.original_filename FROM '(\.[^.]*)$');
            base_name := LEFT(rec.original_filename, CHAR_LENGTH(rec.original_filename) - CHAR_LENGTH(ext_name));
        ELSE
            ext_name := '';
            base_name := rec.original_filename;
        END IF;

        seq := 1;
        LOOP
            -- 控制总长度不超过 original_filename 的 VARCHAR(500)
            candidate := LEFT(base_name, GREATEST(1, 500 - CHAR_LENGTH(ext_name) - CHAR_LENGTH('_' || seq)))
                         || '_' || seq || ext_name;
            EXIT WHEN NOT EXISTS (
                SELECT 1 FROM tm_file_upload
                WHERE tenant_id = rec.tenant_id
                  AND original_filename = candidate
                  AND id <> rec.id
            );
            seq := seq + 1;
        END LOOP;

        UPDATE tm_file_upload
        SET original_filename = candidate,
            updated_at = NOW()
        WHERE id = rec.id;
    END LOOP;
END $$;
