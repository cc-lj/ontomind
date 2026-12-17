-- Step2 AI 映射过滤/纠正汇总：记录被剔除/修正的映射，供「映射洞察」报告汇总展示。
ALTER TABLE tm_instantiation_task ADD COLUMN IF NOT EXISTS mapping_filter_report TEXT;
