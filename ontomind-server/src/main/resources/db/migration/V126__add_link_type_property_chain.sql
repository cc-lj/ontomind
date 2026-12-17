-- V126: 对象属性（LinkType）增加属性链字段。
-- 背景：Markdown 提取本体模型时，LLM 会用 owl:propertyChainAxiom 表达派生对象属性的属性链
--       （如 :hasGrandparent owl:propertyChainAxiom ( :hasParent :hasParent ) .）。
--       此前该公理只存在于 LLM 生成的 ttlContent 里，JSON objectProperties 与 DB LinkType 均无承载字段，
--       保存时后端从 JSON 重建 TTL 会丢失属性链，后续从 DB 重建（syncTtlFromDb/buildTtlFromScratch）也无法恢复。
-- 本列存逗号分隔的 IRI 列表（有序，表示一条链），空串/null 表示无属性链。
ALTER TABLE tm_link_type ADD COLUMN IF NOT EXISTS property_chain TEXT;
