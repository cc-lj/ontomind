#!/usr/bin/env python3
"""交付前校验：对比模板与输出 docx 的结构/占位符残留/字体继承/图表缓存摘要。"""
import argparse
import json
import zipfile
import re
import xml.etree.ElementTree as ET


def _texts(path):
    from docx import Document
    doc = Document(path)
    paras = [(i, p.text or "") for i, p in enumerate(doc.paragraphs)]
    cells = []
    font_missing = []
    for ti, tbl in enumerate(doc.tables):
        for ri, row in enumerate(tbl.rows):
            seen = set()
            for ci, cell in enumerate(row.cells):
                if id(cell._tc) in seen:
                    continue
                seen.add(id(cell._tc))
                t = (cell.text or "").strip()
                if t:
                    cells.append({"table": ti, "r": ri, "c": ci, "text": t[:120]})
                    run = cell.paragraphs[0].runs[0] if cell.paragraphs and cell.paragraphs[0].runs else None
                    if run is not None and run.font.name is None and run.font.size is None:
                        font_missing.append({"table": ti, "r": ri, "c": ci})
    return doc, paras, cells, font_missing


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("template")
    ap.add_argument("output")
    args = ap.parse_args()
    tdoc, tparas, tcells, _ = _texts(args.template)
    odoc, oparas, ocells, ofont_missing = _texts(args.output)
    star_paras = [{"index": i, "text": t[:120]} for i, t in oparas if "*" in t]
    star_cells = [c for c in ocells if "*" in c["text"]]

    chart_check = []
    try:
        def chart_vals(path):
            out = {}
            with zipfile.ZipFile(path) as z:
                for n in sorted(z.namelist()):
                    if re.fullmatch(r"word/charts/chart\d+\.xml", n):
                        root = ET.fromstring(z.read(n))
                        vals = [v.text or "" for v in root.findall(
                            ".//{http://schemas.openxmlformats.org/drawingml/2006/chart}val//"
                            "{http://schemas.openxmlformats.org/drawingml/2006/chart}pt/"
                            "{http://schemas.openxmlformats.org/drawingml/2006/chart}v")]
                        out[n] = vals
            return out
        tv, ov = chart_vals(args.template), chart_vals(args.output)
        for n in sorted(set(tv) | set(ov)):
            chart_check.append({
                "file": n,
                "sameCachedValues": tv.get(n) == ov.get(n),
                "templatePoints": len(tv.get(n, [])),
                "outputPoints": len(ov.get(n, [])),
            })
    except Exception as e:
        chart_check.append({"error": str(e)})

    res = {
        "template": {
            "paragraphs": len(tdoc.paragraphs), "tables": len(tdoc.tables),
            "sections": len(tdoc.sections), "inlineShapes": len(tdoc.inline_shapes),
        },
        "output": {
            "paragraphs": len(odoc.paragraphs), "tables": len(odoc.tables),
            "sections": len(odoc.sections), "inlineShapes": len(odoc.inline_shapes),
        },
        "structurePreserved": (
            len(tdoc.paragraphs) == len(odoc.paragraphs)
            and len(tdoc.tables) == len(odoc.tables)
            and len(tdoc.sections) == len(odoc.sections)
        ),
        "residualStarParagraphs": star_paras[:30],
        "residualStarCells": star_cells[:30],
        "fontMissingCells": ofont_missing[:30],
        "fontMissingCellCount": len(ofont_missing),
        "charts": chart_check,
    }
    print(json.dumps(res, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
