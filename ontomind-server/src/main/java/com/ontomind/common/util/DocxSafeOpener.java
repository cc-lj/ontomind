package com.ontomind.common.util;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.util.IOUtils;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 安全打开 OPC 格式（.docx / .xlsx / .pptx）文件的工具类。
 * <p>
 * 兼容两类非标准 OPC 文件：
 * <ol>
 * <li>WPS / 旧版 Office 生成的 OPC 文件在 docProps/core.xml 中
 * &lt;dcterms:created&gt; / &lt;dcterms:modified&gt; 元素可能缺少
 * xsi:type="dcterms:W3CDTF" 属性，不符合 OOXML 严格规范，
 * Apache POI 5.2.5 默认会拒绝解析这类文件。</li>
 * <li>WPS / 流式工具生成的 ZIP 使用 data descriptor（本地文件头 size=0，
 * 真实大小写在数据描述符里）。JDK 9+ 的 {@link java.util.zip.ZipInputStream}
 * 读取这类条目会抛 "invalid entry size (expected 0 but got N bytes)"，
 * 导致 POI 的 WorkbookFactory.create(InputStream) 解析失败。</li>
 * </ol>
 * 本工具统一用 {@link ZipSecureFile}（基于 ZipFile，读取中央目录，天然兼容
 * data descriptor）读取，再用 {@link ZipOutputStream} 重写成标准本地头，
 * 同时顺带修复 core.xml 的 xsi:type 属性。
 * </p>
 *
 * <p>用法：</p>
 * <pre>{@code
 * // .docx
 * XWPFDocument docx = DocxSafeOpener.open(inputStream);
 *
 * // .xlsx
 * Workbook wb = WorkbookFactory.create(DocxSafeOpener.safeInputStream(inputStream));
 *
 * // .pptx
 * XMLSlideShow ppt = new XMLSlideShow(DocxSafeOpener.safeInputStream(inputStream));
 * }</pre>
 */
@Slf4j
public final class DocxSafeOpener {

    private static final String CORE_XML_PATH = "docProps/core.xml";

    static {
        // 放宽 ZIP 解压压缩比安全阈值：Apache POI 默认 0.01（1:100），
        // 部分文档内嵌字体（如 word/fonts/font5.odtff）压缩率略高于 100:1，
        // 会被误判为 Zip 炸弹而拒绝解压。调低到 0.001（1:1000）以放行此类小文件。
        ZipSecureFile.setMinInflateRatio(0.001);

        // 放宽 POI 单条记录（如 sharedStrings.xml / 各 sheet 的 XML）字节数上限。
        // 默认 100,000,000（100MB）：大 Excel（如 65MB 压缩包，解压后单条目远超 100MB）
        // 导入存量表时会被误判为损坏文件拒绝解析。上调到 1GB，覆盖常见大数据量 Excel，
        // 同时仍保留对异常超大记录的上限保护（避免损坏文件触发 OOM）。
        IOUtils.setByteArrayMaxOverride(1024 * 1024 * 1024);
    }

    private DocxSafeOpener() {
        // utility class
    }

    /**
     * 安全打开 .docx 文件（便捷方法）。
     *
     * @param inputStream docx 文件的输入流
     * @return XWPFDocument 实例
     * @throws IOException 如果打开失败
     */
    public static XWPFDocument open(InputStream inputStream) throws IOException {
        return new XWPFDocument(safeInputStream(inputStream));
    }

    /**
     * 获取经过兼容性修复与标准化重写的输入流（内存态），适用于所有 OPC 格式的 DOM 调用方。
     * <p>
     * 内部先流式写入临时文件做标准化，再读回字节数组。DOM 调用方（WorkbookFactory /
     * XWPFDocument / XMLSlideShow）本身要把整个文件展开成对象树，内存不是瓶颈；这里统一走
     * 文件中转，避免 data descriptor 重建时的 {@code ByteArrayOutputStream} 双份拷贝。
     * </p>
     *
     * @param inputStream 原始文件输入流
     * @return 经过兼容性处理的输入流（内存态，调用方无需 close）
     * @throws IOException 如果读取或处理失败
     */
    public static InputStream safeInputStream(InputStream inputStream) throws IOException {
        Path normalized = normalizeToTempFile(inputStream);
        try {
            return new ByteArrayInputStream(Files.readAllBytes(normalized));
        } finally {
            Files.deleteIfExists(normalized);
        }
    }

    /**
     * 流式标准化到临时文件：原始流直接写入临时文件（不整份读入堆内存），再按需重建为标准 ZIP。
     * 供流式读取器（如 {@code ExcelStreamReader}）使用，避免大 xlsx 在 {@code readAllBytes} +
     * 内存重建上吃掉数倍文件大小的堆。
     *
     * @param inputStream 原始文件输入流
     * @return 标准化后的临时文件路径（调用方使用完毕后需自行删除）
     * @throws IOException 如果读取或处理失败
     */
    public static Path normalizeToTempFile(InputStream inputStream) throws IOException {
        Path source = Files.createTempFile("ontomind-opc-src", ".tmp");
        try {
            Files.copy(inputStream, source, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.deleteIfExists(source);
            throw e;
        }
        try {
            return normalizeZipFile(source);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(source);
            throw e;
        }
    }

    /**
     * 基于 ZipFile（中央目录）标准化单个 OPC 文件：
     * 1. 兼容 data descriptor 的流式 ZIP；
     * 2. 修复 core.xml 缺少的 xsi:type 属性（如有）；
     * 3. 需要时重建为标准 ZIP（本地头带正确 size/crc），重建时流式写入新临时文件。
     *    仅当既无需修 core.xml 也无 data descriptor 时直接复用原文件，省去逐条目
     *    inflate+deflate 的昂贵开销。
     *
     * @param source 待标准化的文件
     * @return 标准化后的文件路径（可能复用 source，也可能是重建出的新文件）
     * @throws IOException 如果 ZIP 处理失败
     */
    static Path normalizeZipFile(Path source) throws IOException {
        boolean needRebuild = false;
        String fixedCoreXml = null;
        Path rebuilt = null;

        try (ZipSecureFile zipFile = new ZipSecureFile(source.toFile())) {
            ZipArchiveEntry coreEntry = zipFile.getEntry(CORE_XML_PATH);
            if (coreEntry != null) {
                try (InputStream in = zipFile.getInputStream(coreEntry)) {
                    String original = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    String fixed = fixCoreXmlContent(original);
                    if (!fixed.equals(original)) {
                        log.info("检测到 core.xml 缺少 xsi:type 属性，自动修复");
                        fixedCoreXml = fixed;
                        needRebuild = true;
                    }
                }
            }

            // 检查是否有条目使用 data descriptor（流式 ZIP，本地头 size=0）。
            // 此类文件必须重写，否则 JDK ZipInputStream 解析会失败。
            if (!needRebuild) {
                Enumeration<ZipArchiveEntry> entries = zipFile.getEntries();
                while (entries.hasMoreElements()) {
                    if (entries.nextElement().getGeneralPurposeBit().usesDataDescriptor()) {
                        needRebuild = true;
                        break;
                    }
                }
            }

            if (!needRebuild) {
                return source;
            }
            rebuilt = rebuildZipToFile(zipFile, fixedCoreXml);
        }

        // zipFile 已关闭，此时才能安全删除 source（Windows 下文件被 ZipFile 占用时删除会失败）
        Files.deleteIfExists(source);
        return rebuilt;
    }

    /**
     * 基于 ZipFile 逐条重写 ZIP 到新临时文件。每条目写入前先设置正确的 size 与 crc，
     * 使 ZipOutputStream 生成标准本地头（不含 data descriptor）。
     */
    private static Path rebuildZipToFile(ZipSecureFile zipFile, String fixedCoreXml) throws IOException {
        Path out = Files.createTempFile("ontomind-opc-out", ".tmp");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
            Enumeration<ZipArchiveEntry> entries = zipFile.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                ZipEntry outEntry = new ZipEntry(entry.getName());

                if (CORE_XML_PATH.equals(entry.getName()) && fixedCoreXml != null) {
                    // 替换为修复后的 core.xml
                    byte[] fixed = fixedCoreXml.getBytes(StandardCharsets.UTF_8);
                    outEntry.setSize(fixed.length);
                    CRC32 crc = new CRC32();
                    crc.update(fixed);
                    outEntry.setCrc(crc.getValue());
                    zos.putNextEntry(outEntry);
                    zos.write(fixed);
                } else {
                    // 中央目录里的 size/crc 对 data descriptor 条目同样正确
                    outEntry.setSize(entry.getSize());
                    outEntry.setCrc(entry.getCrc());
                    zos.putNextEntry(outEntry);
                    try (InputStream in = zipFile.getInputStream(entry)) {
                        in.transferTo(zos);
                    }
                }
                zos.closeEntry();
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(out);
            throw e;
        }
        return out;
    }

    /**
     * 修复 core.xml 内容：为缺少 xsi:type 属性的 dcterms:created 和
     * dcterms:modified 元素添加 xsi:type="dcterms:W3CDTF"。
     * <p>
     * WPS / 旧版 Office 产出：
     * <pre>{@code <dcterms:created>2024-01-01T00:00:00Z</dcterms:created>}</pre>
     * 标准格式：
     * <pre>{@code <dcterms:created xsi:type="dcterms:W3CDTF">2024-01-01T00:00:00Z</dcterms:created>}</pre>
     * </p>
     */
    static String fixCoreXmlContent(String xml) {
        String result = xml;

        // 仅匹配不含 xsi:type 属性的标签（已有 xsi:type 的不会被替换）
        result = result.replace(
                "<dcterms:created>",
                "<dcterms:created xsi:type=\"dcterms:W3CDTF\">"
        );
        result = result.replace(
                "<dcterms:modified>",
                "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">"
        );

        return result;
    }
}
