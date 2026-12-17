#!/usr/bin/env python3
"""紧凑探测 docx 模板结构（段落/表格/字体/图表缓存/占位符），避免输出整份 XML。"""
import argparse
import json
import re
import sys
import zipfile
import xml.etree.ElementTree as ET

NS = {
    "w": "http://schemas.openxmlformats.org/wordprocessingml/2006/main",
    "c": "http://schemas.openxmlformats.org/drawingml/2006/chart",
    "a": "http://schemas.openxmlformats.org/drawingml/2006/main",
}


def _trunc(text, n):
    text = (text or "").strip().replace("\r", "").replace("\n", " / ")
    return text if len(text) <= n else text[:n] + "…"


def _run_font(run):
    rpr = run._element.rPr
    ea = None
    if rpr is not None and rpr.rFonts is not None:
        ea = rpr.rFonts.get("{http://schemas.openxmlformats.org/wordprocessingml/2006/main}eastAsia")
    return {
        "name": run.font.name,
        "eastAsia": ea,
        "size": int(run.font.size.pt) if run.font.size else None,
        "bold": run.font.bold,
    }


def _chart_summary(z):
    out = []
    names = sorted(n for n in z.namelist() if re.fullmatch(r"word/charts/chart\d+\.xml", n))
    for name in names:
        try:
            root = ET.fromstring(z.read(name))
        except Exception as e:
            out.append({"file": name, "error": str(e)})
            continue
        title = "".join(t.text or "" for t in root.findall(".//c:title//a:t", NS)).strip()
        series = []
        for ser in root.findall(".//c:ser", NS):
            sname = "".join(t.text or "" for t in ser.findall(".//c:tx//a:t", NS)).strip()
            cats = [v.text or "" for v in ser.findall(".//c:cat//c:pt/c:v", NS) or ser.findall(".//c:cat//c:pt", NS)]
            # 兼容 strCache / numCache / pt 结构
            if not cats:
                cats = [(pt.findtext("c:v", default="", namespaces=NS) or "")
                        for pt in ser.findall(".//c:cat//c:pt", NS)]
            vals = [(v.text or "") for v in ser.findall(".//c:val//c:numCache//c:pt/c:v", NS)]
            if not vals:
                vals = [(v.text or "") for v in ser.findall(".//c:val//c:pt/c:v", NS)]
            series.append({
                "name": _trunc(sname, 40),
                "categories": cats[:20],
                "values": vals[:20],
                "pointCount": len(vals),
            })
        out.append({"file": name, "title": _trunc(title, 80), "series": series})
    return out


def inspect(path, max_cells=200):
    try:
        from docx import Document
    except Exception as e:
        return {"error": "python-docx unavailable: %s" % e}
    doc = Document(path)
    paragraphs = []
    placeholders = []
    for i, p in enumerate(doc.paragraphs):
        text = p.text or ""
        if not text.strip():
            continue
        item = {
            "index": i,
            "style": p.style.name if p.style else None,
            "text": _trunc(text, 160),
            "runs": len(p.runs),
        }
        if p.runs:
            item["font"] = _run_font(p.runs[0])
        paragraphs.append(item)
        if "*" in text:
            placeholders.append({"type": "paragraph", "index": i, "text": _trunc(text, 120)})

    tables = []
    cell_count = 0
    for ti, tbl in enumerate(doc.tables):
        rows = len(tbl.rows)
        cols = len(tbl.columns)
        tinfo = {"index": ti, "rows": rows, "cols": cols, "cells": []}
        for ri, row in enumerate(tbl.rows):
            seen = set()
            for ci, cell in enumerate(row.cells):
                key = id(cell._tc)
                if key in seen:
                    continue
                seen.add(key)
                text = (cell.text or "").strip()
                if not text:
                    continue
                if cell_count >= max_cells:
                    tinfo["cellsTruncated"] = True
                    break
                c = {"r": ri, "c": ci, "text": _trunc(text, 120)}
                if cell.paragraphs and cell.paragraphs[0].runs:
                    c["font"] = _run_font(cell.paragraphs[0].runs[0])
                tinfo["cells"].append(c)
                cell_count += 1
                if "*" in text:
                    placeholders.append({"type": "table_cell", "table": ti, "r": ri, "c": ci,
                                         "text": _trunc(text, 120)})
            if tinfo.get("cellsTruncated"):
                break
        tables.append(tinfo)

    charts = []
    try:
        with zipfile.ZipFile(path) as z:
            charts = _chart_summary(z)
    except Exception as e:
        charts = [{"error": str(e)}]

    return {
        "file": path,
        "paragraphCount": len(doc.paragraphs),
        "tableCount": len(doc.tables),
        "sectionCount": len(doc.sections),
        "inlineShapes": len(doc.inline_shapes),
        "paragraphs": paragraphs,
        "tables": tables,
        "charts": charts,
        "placeholders": placeholders[:200],
        "placeholderCount": len(placeholders),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("path")
    ap.add_argument("--max-cells", type=int, default=200)
    ap.add_argument("--format", choices=["json", "md"], default="json")
    args = ap.parse_args()
    res = inspect(args.path, max_cells=args.max_cells)
    if args.format == "md":
        lines = ["# 模板摘要: `%s`" % args.path,
                 "- 段落 %s / 表格 %s / 图表 %s / 占位符 %s" % (
                     res.get("paragraphCount"), res.get("tableCount"),
                     len(res.get("charts") or []), res.get("placeholderCount"))]
        for p in res.get("paragraphs", []):
            lines.append("- P%03d [%s] %s" % (p["index"], p.get("style"), p["text"]))
        for t in res.get("tables", []):
            lines.append("- 表%d: %dx%d" % (t["index"], t["rows"], t["cols"]))
            for c in t.get("cells", [])[:80]:
                lines.append("  - R%dC%d: %s" % (c["r"], c["c"], c["text"]))
        for ch in res.get("charts", []):
            lines.append("- 图表 %s: %s | %s" % (ch.get("file"), ch.get("title"),
                                                 [s.get("values") for s in ch.get("series", [])]))
        print("\n".join(lines))
    else:
        print(json.dumps(res, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
