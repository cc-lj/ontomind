package com.ontomind.common.util;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.RichTextString;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.SAXParserFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 流式读取 .xlsx 的 Excel 阅读器。
 * <p>
 * 与 {@code WorkbookFactory.create(...)}（DOM 模型，整份 Excel 展开成对象，几十万行的
 * xlsx 会吃掉数 GB 堆）不同，本类用 POI 的 {@link XSSFReader} + SAX 逐行解析 sheet XML，
 * 内存只保留共享字符串表 + 单行数据，适合大批量导入与预览场景。
 * </p>
 * <p>
 * 单元格取值语义与 {@code DataImportServiceImpl#getCellValueAsString(Cell)} 对齐：
 * 文本/内联字符串 → 字符串；数值按样式判断是否为日期（日期转无时区的本地日期/时间字符串，否则整型/浮点）；
 * 布尔 → "true"/"false"；公式取缓存结果；空白/错误 → ""。行内缺列以 "" 补齐。
 * </p>
 * <p>
 * 行回调按 XML 中 {@code <row>} 出现的顺序逐行触发（含空行），rowIndex 为 0 起的顺序号，
 * 与 DOM 的 {@code for (Row row : sheet)} 迭代顺序一致，方便调用方复用表头跳过/空行跳过逻辑。
 * </p>
 */
public final class ExcelStreamReader {

    private ExcelStreamReader() {
        // utility class
    }

    /** 行回调：rowIndex 为 0 起的顺序号（含空行），values 按列位置存放单元格字符串（缺列以 "" 补齐）。 */
    public interface RowConsumer {
        void accept(int rowIndex, List<String> values) throws Exception;
    }

    /**
     * 流式遍历 xlsx 的某个 sheet 的所有行（含空行），返回该 sheet 的最大行号（1 起，取
     * {@code <row r="N">} 的 N；无 r 属性时退化为行数）。可用于换算总行数。
     *
     * @param inputStream 原始文件流（会先经 {@link DocxSafeOpener} 做 WPS/data-descriptor 兼容处理）
     * @param sheetName   目标 sheet 名；null/空 取第一个 sheet，找不到时回退第一个 sheet
     * @param consumer    行回调
     * @return 最大行号（1 起），空 sheet 返回 0
     */
    public static int forEachRow(InputStream inputStream, String sheetName, RowConsumer consumer) throws Exception {
        return forEachRow(inputStream, sheetName, -1, consumer);
    }

    /**
     * 同上，但最多只回调 {@code maxRows} 行（含空行），达到后提前结束解析。
     *
     * @param maxRows 最多回调的行数；&lt;=0 表示不限制
     */
    public static int forEachRow(InputStream inputStream, String sheetName, int maxRows, RowConsumer consumer) throws Exception {
        Path tmp = DocxSafeOpener.normalizeToTempFile(inputStream);
        try {
            try (OPCPackage pkg = OPCPackage.open(tmp.toFile())) {
                XSSFReader reader = new XSSFReader(pkg);
                WorkbookMeta meta = resolveWorkbook(pkg, sheetName);
                ReadOnlySharedStringsTable sst = new ReadOnlySharedStringsTable(pkg);
                StylesTable styles = reader.getStylesTable();

                Iterator<InputStream> sheets = reader.getSheetsData();
                InputStream target = null;
                for (int i = 0; i <= meta.sheetIndex; i++) {
                    if (!sheets.hasNext()) {
                        return 0;
                    }
                    InputStream cur = sheets.next();
                    if (i == meta.sheetIndex) {
                        target = cur;
                    } else {
                        cur.close();
                    }
                }
                if (target == null) {
                    return 0;
                }
                try (InputStream sheet = target) {
                    XMLReader parser = newXmlReader();
                    SheetHandler handler = new SheetHandler(sst, styles, meta.date1904, maxRows, consumer);
                    parser.setContentHandler(handler);
                    try {
                        parser.parse(new InputSource(sheet));
                    } catch (StopSignal ignored) {
                        // 达到 maxRows 上限或调用方主动中止（如取消导入），正常提前结束
                    }
                    return handler.maxRowRef;
                }
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** workbook.xml 的关键元信息：sheet 下标 + 是否使用 1904 日期系统。 */
    private static final class WorkbookMeta {
        final int sheetIndex;
        final boolean date1904;

        WorkbookMeta(int sheetIndex, boolean date1904) {
            this.sheetIndex = sheetIndex;
            this.date1904 = date1904;
        }
    }

    /**
     * 从 xl/workbook.xml 解析 sheet 名列表映射到 sheetName 的下标（找不到/null → 0），
     * 同时读取 {@code workbookPr@date1904} 判断是否使用 1904 日期系统。
     */
    private static WorkbookMeta resolveWorkbook(OPCPackage pkg, String sheetName) throws Exception {
        List<String> names = new ArrayList<>();
        boolean[] date1904 = {false};
        PackagePart workbookPart = null;
        for (PackagePart part : pkg.getParts()) {
            if ("/xl/workbook.xml".equals(part.getPartName().getName())) {
                workbookPart = part;
                break;
            }
        }
        if (workbookPart == null) {
            return new WorkbookMeta(0, false);
        }
        try (InputStream in = workbookPart.getInputStream()) {
            XMLReader parser = newXmlReader();
            parser.setContentHandler(new DefaultHandler() {
                @Override
                public void startElement(String uri, String localName, String qName, Attributes atts) {
                    if ("workbookPr".equals(qName)) {
                        String v = atts.getValue("date1904");
                        date1904[0] = "1".equals(v) || "true".equalsIgnoreCase(v);
                    } else if ("sheet".equals(qName)) {
                        names.add(atts.getValue("name"));
                    }
                }
            });
            parser.parse(new InputSource(in));
        }
        int idx = (sheetName == null || sheetName.isBlank()) ? 0 : names.indexOf(sheetName);
        return new WorkbookMeta(idx >= 0 ? idx : 0, date1904[0]);
    }

    private static XMLReader newXmlReader() throws Exception {
        SAXParserFactory factory = SAXParserFactory.newInstance();
        // 关闭命名空间感知，直接用 qName 匹配，与 POI 自带的 XSSFSheetXMLHandler 用法一致
        factory.setNamespaceAware(false);
        try {
            // 关闭外部实体，防 XXE
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        } catch (Exception ignored) {
            // 部分解析器不支持这些安全特性，忽略
        }
        return factory.newSAXParser().getXMLReader();
    }

    /** 中断解析、把行回调抛出的原始异常带回调用方的包装异常。 */
    private static final class RowAbortException extends RuntimeException {
        RowAbortException(Exception cause) {
            super(cause.getMessage(), cause);
        }
    }

    /**
     * 提前终止 SAX 解析的信号：既用于达到 maxRows 上限，也供调用方在 {@link RowConsumer}
     * 中主动抛出（如用户取消导入）。由 {@link #forEachRow} 静默吞掉，非错误。
     */
    public static final class StopSignal extends RuntimeException {
        public StopSignal() {
            super(null, null, false, false);
        }
    }

    private static final class SheetHandler extends DefaultHandler {
        private final ReadOnlySharedStringsTable sst;
        private final StylesTable styles;
        private final boolean date1904;
        private final RowConsumer consumer;
        private final int maxRows;

        private final List<String> currentRow = new ArrayList<>();
        private int currentRowIndex = -1;
        int maxRowRef = 0;

        // 单元格解析状态
        private boolean inCell = false;
        private int colIndex = -1;
        private int styleIndex = -1;
        private String cellType = null;
        private boolean isFormula = false;
        private boolean inValue = false;
        private final StringBuilder value = new StringBuilder();

        // 内联字符串状态
        private boolean inInlineStr = false;
        private boolean inText = false;
        private final StringBuilder inlineStr = new StringBuilder();

        SheetHandler(ReadOnlySharedStringsTable sst, StylesTable styles, boolean date1904, int maxRows, RowConsumer consumer) {
            this.sst = sst;
            this.styles = styles;
            this.date1904 = date1904;
            this.maxRows = maxRows;
            this.consumer = consumer;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts) {
            if ("row".equals(qName)) {
                currentRow.clear();
                currentRowIndex++;
                int r = parseRowIndex(atts.getValue("r"));
                int effective = r > 0 ? r : currentRowIndex + 1;
                if (effective > maxRowRef) {
                    maxRowRef = effective;
                }
            } else if ("c".equals(qName)) {
                inCell = true;
                value.setLength(0);
                inlineStr.setLength(0);
                isFormula = false;
                inValue = false;
                inInlineStr = false;
                inText = false;
                cellType = atts.getValue("t");
                colIndex = parseColumnIndex(atts.getValue("r"));
                String s = atts.getValue("s");
                styleIndex = (s == null || s.isEmpty()) ? -1 : Integer.parseInt(s.trim());
            } else if (inCell && "f".equals(qName)) {
                isFormula = true;
            } else if (inCell && "is".equals(qName)) {
                inInlineStr = true;
            } else if (inCell && inInlineStr && "t".equals(qName)) {
                inText = true;
            } else if (inCell && !inInlineStr && "v".equals(qName)) {
                inValue = true;
                value.setLength(0);
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            if (inValue) {
                value.append(ch, start, length);
            } else if (inText) {
                inlineStr.append(ch, start, length);
            }
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            if ("c".equals(qName)) {
                setCell(colIndex, resolveCellValue());
                inCell = false;
                colIndex = -1;
                styleIndex = -1;
                cellType = null;
                isFormula = false;
                inValue = false;
                inInlineStr = false;
                inText = false;
            } else if (inCell && "v".equals(qName)) {
                inValue = false;
            } else if (inCell && "t".equals(qName)) {
                inText = false;
            } else if (inCell && "is".equals(qName)) {
                inInlineStr = false;
            } else if ("row".equals(qName)) {
                // 逐行回调（含空行），顺序与 DOM 的 for (Row row : sheet) 一致
                try {
                    consumer.accept(currentRowIndex, new ArrayList<>(currentRow));
                } catch (StopSignal s) {
                    throw s;
                } catch (Exception e) {
                    throw new RowAbortException(e);
                }
                if (maxRows > 0 && currentRowIndex + 1 >= maxRows) {
                    throw new StopSignal();
                }
            }
        }

        private String resolveCellValue() {
            String raw = value.toString();
            if (isFormula) {
                if ("str".equals(cellType)) return raw;
                if ("b".equals(cellType)) return "1".equals(raw.trim()) ? "true" : "false";
                if ("e".equals(cellType)) return "";
                if ("s".equals(cellType)) return sharedString(raw);
                return numberToString(raw, false);
            }
            if ("inlineStr".equals(cellType)) return inlineStr.toString();
            if ("s".equals(cellType)) return sharedString(raw);
            if ("b".equals(cellType)) return "1".equals(raw.trim()) ? "true" : "false";
            if ("e".equals(cellType)) return "";
            if ("d".equals(cellType)) return normalizeIsoDateCell(raw);
            return numberToString(raw, true);
        }

        private String sharedString(String raw) {
            try {
                int idx = Integer.parseInt(raw.trim());
                RichTextString s = sst.getItemAt(idx);
                return s == null ? "" : s.getString();
            } catch (Exception e) {
                return "";
            }
        }

        private String numberToString(String raw, boolean checkDate) {
            if (raw == null || raw.trim().isEmpty()) {
                return "";
            }
            try {
                double num = Double.parseDouble(raw.trim());
                if (checkDate && styles != null && styleIndex >= 0) {
                    try {
                        XSSFCellStyle style = styles.getStyleAt(styleIndex);
                        if (style != null) {
                            short fmtIdx = style.getDataFormat();
                            String fmt = style.getDataFormatString();
                            if (fmt != null && DateUtil.isADateFormat(fmtIdx, fmt)) {
                                return formatLocalDateTime(DateUtil.getLocalDateTime(num, date1904), fmt);
                            }
                        }
                    } catch (Exception ignored) {
                        // 样式缺失时按普通数值处理
                    }
                }
                if (num == Math.floor(num) && !Double.isInfinite(num)) {
                    return String.valueOf((long) num);
                }
                return String.valueOf(num);
            } catch (NumberFormatException e) {
                return "";
            }
        }

        private void setCell(int colIdx, String v) {
            int idx = colIdx;
            if (idx < 0) {
                idx = currentRow.size();
            }
            while (currentRow.size() <= idx) {
                currentRow.add("");
            }
            currentRow.set(idx, v);
        }
    }

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter DATETIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 把 Excel 日期单元格里的本地日期时间格式化为无时区字符串：
     * 单元格样式不含时间部分 → {@code yyyy-MM-dd}；含时间部分 → {@code yyyy-MM-dd HH:mm:ss}。
     * Excel 日期序列号本身是无时区的本地值，不能再换算成 UTC Instant（否则会带上 Z 并偏移 8 小时）。
     */
    public static String formatLocalDateTime(LocalDateTime ldt, String formatString) {
        if (ldt == null) {
            return "";
        }
        if (formatHasTimeComponent(formatString, ldt)) {
            return ldt.truncatedTo(ChronoUnit.SECONDS).format(DATETIME_FORMATTER);
        }
        return ldt.toLocalDate().format(DATE_FORMATTER);
    }

    private static boolean formatHasTimeComponent(String formatString, LocalDateTime ldt) {
        if (formatString == null || formatString.isEmpty()) {
            return ldt.toLocalTime().getHour() != 0 || ldt.toLocalTime().getMinute() != 0
                    || ldt.toLocalTime().getSecond() != 0;
        }
        // 去掉引号字面量、转义字符和方括号区段（颜色/条件/区域等），避免误判
        StringBuilder cleaned = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < formatString.length(); i++) {
            char c = formatString.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '"') {
                inQuote = !inQuote;
                continue;
            }
            if (inQuote) {
                continue;
            }
            if (c == '[') {
                int end = formatString.indexOf(']', i);
                if (end > i) {
                    i = end;
                    continue;
                }
            }
            cleaned.append(Character.toLowerCase(c));
        }
        // 自定义格式可含多段（正数;负数;零;文本），只看第一段
        int semi = cleaned.indexOf(";");
        if (semi >= 0) {
            cleaned.setLength(semi);
        }
        // 出现 h（时）或 s（秒）判定含时间部分（只有 m 时无法区分月/分，常见时间格式必带 h 或 s）
        return cleaned.indexOf("h") >= 0 || cleaned.indexOf("s") >= 0;
    }

    /**
     * 规范 Excel ISO 日期单元格（t="d"）的取值：剥离末尾的 Z / ±HH:mm 时区标记，
     * 保持无时区的本地墙上时间与其它日期单元格输出一致。
     */
    private static String normalizeIsoDateCell(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        if (s.endsWith("Z") || s.endsWith("z")) {
            s = s.substring(0, s.length() - 1);
        } else if (s.length() > 6) {
            char sign = s.charAt(s.length() - 6);
            if ((sign == '+' || sign == '-') && s.charAt(s.length() - 3) == ':') {
                s = s.substring(0, s.length() - 6);
            }
        }
        // 含时间部分时统一成与数值日期单元格一致的 yyyy-MM-dd HH:mm:ss（含小数秒则截到秒）
        if (s.indexOf('T') > 0) {
            try {
                return LocalDateTime.parse(s, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                        .truncatedTo(ChronoUnit.SECONDS).format(DATETIME_FORMATTER);
            } catch (Exception ignored) {
                // 无法解析时原样返回
            }
        }
        return s;
    }

    /** 把行引用（如 "5"）解析成 1 起的行号，非法/缺失返回 -1。 */
    private static int parseRowIndex(String ref) {
        if (ref == null || ref.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(ref.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 把列引用（如 "A1"、"AA12"）转成 0 起列下标，非法返回 -1。 */
    private static int parseColumnIndex(String ref) {
        if (ref == null || ref.isEmpty()) {
            return -1;
        }
        int col = 0;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= '0' && ch <= '9') {
                break;
            }
            col = col * 26 + (Character.toUpperCase(ch) - 'A' + 1);
        }
        return col - 1;
    }
}
