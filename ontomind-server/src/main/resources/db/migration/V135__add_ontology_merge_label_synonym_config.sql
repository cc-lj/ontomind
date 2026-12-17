-- V135: 本体提取后处理——数据属性 label 去重合并的同义后缀组 / 冗余限定后缀
-- 概念层（MD）与表结构列层同一字段不同名时归一化，避免「台区编号」「台区编码」这类同义两条并存。
-- 均为逗号/分号分隔文本，可在「系统管理 → 系统配置参数」后台调整；留空即关闭对应归一化。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('ontology.merge.label-synonym-groups', '编号,编码;名称,名字', '本体数据属性 label 去重合并的同义后缀组（分号分隔组、组内逗号分隔，归一化到组内首个 token）：如「编号,编码」使「台区编号」「台区编码」归并为一条。留空则仅精确 label 合并'),
('ontology.merge.label-redundant-suffixes', '全称', '本体数据属性 label 去重合并前要剥离的冗余限定后缀（逗号分隔）：如「全称」使「台区名称全称」归一化为「台区名称」。留空则不剥离')
ON CONFLICT (config_key) DO NOTHING;
