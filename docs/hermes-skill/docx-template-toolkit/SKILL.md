---
name: docx-template-toolkit
description: 紧凑探测/校验 docx 模板结构（段落占位、表格网格、run/字体、图表缓存摘要），避免把整份 XML/全表 dump 进上下文；用于模板化月报/报告生成与交付前校验。
version: 1.0.0
category: reporting
---

# DOCX 模板探测与校验工具

用途：生成「按模板格式填写」的 Word 报告时，先用本技能脚本一次性拿到**紧凑的模板映射**，
再批量取数/计算/填充/校验。禁止直接 `print` 完整 `word/charts/*.xml` 或整份文档 XML。

## 脚本

### 1. 探测模板结构（紧凑输出）

```bash
python ~/.hermes/skills/docx-template-toolkit/scripts/inspect_docx.py <template.docx>
```

输出 JSON，包含：
- `paragraphs`：非空段落索引、样式、文本（截断 160 字符）、run 数、首个 run 字体；
- `tables`：行列数、表头与含占位符 `*` 的单元格坐标/文本（截断 120 字符），不展开样式噪音；
- `charts`：图表标题、系列名、分类、缓存值摘要（从 chart XML 的 c:strCache/c:numCache 提取），不输出 XML；
- `placeholders`：所有含 `*` 占位符的段落/单元格位置清单。

可选：`--max-cells 200` 控制表格单元格输出上限；`--format md` 输出 Markdown 摘要。

### 2. 交付前校验

```bash
python ~/.hermes/skills/docx-template-toolkit/scripts/verify_docx.py <template.docx> <output.docx>
```

输出紧凑 JSON：段落/表格数量是否保持、正文与表格中残留 `*` 占位符位置、
已填单元格字体是否继承（None 字体告警）、图表缓存值摘要。异常只列前 30 条。

## 约定与流程

1. 先 `inspect_docx.py` 一次拿到模板结构和占位符清单（不要逐段/逐 XML 探查）。
2. 数据获取、计算、按模板填充写成**一个**脚本批量执行；大结果落文件，只打印断言/摘要。
3. 填充时优先复用模板已有单元格/段落首个 run 的字体属性（宋体五号等）；空单元格需显式补字体，
   避免输出打开后字号异常。
4. 图表若用模板自带缓存数据，需确认缓存值与本期数据一致，或改写 chart XML 的缓存值；交付时说明。
5. 最后运行 `verify_docx.py` 确认无残留占位符与结构丢失，再在回答里逐一点名生成的文件名。
