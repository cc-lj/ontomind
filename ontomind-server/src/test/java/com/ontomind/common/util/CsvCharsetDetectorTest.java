package com.ontomind.common.util;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CsvCharsetDetector 单元测试：验证中文 CSV 编码自动识别。
 */
class CsvCharsetDetectorTest {

    private static final Charset GB18030 = Charset.forName("GB18030");

    @Test
    void detectsGbkEncodedChineseAsGb18030() {
        byte[] gbk = "阳光小区接入点1".getBytes(GB18030);
        assertEquals(GB18030, CsvCharsetDetector.detect(gbk));
    }

    @Test
    void detectsUtf8EncodedChineseAsUtf8() {
        byte[] utf8 = "阳光小区接入点1".getBytes(StandardCharsets.UTF_8);
        assertEquals(StandardCharsets.UTF_8, CsvCharsetDetector.detect(utf8));
    }

    @Test
    void detectsUtf8BomAsUtf8() {
        byte[] utf8 = "hello".getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[utf8.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(utf8, 0, withBom, 3, utf8.length);
        assertEquals(StandardCharsets.UTF_8, CsvCharsetDetector.detect(withBom));
    }

    @Test
    void detectsUtf16LeBom() {
        byte[] utf16 = "中文".getBytes(StandardCharsets.UTF_16LE);
        assertEquals(StandardCharsets.UTF_16LE, CsvCharsetDetector.detect(utf16));
    }

    @Test
    void pureAsciiFallsBackToUtf8() {
        assertEquals(StandardCharsets.UTF_8, CsvCharsetDetector.detect("relation_id,abc".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void autoDetectReaderDecodesGbkCsvCorrectly() throws Exception {
        String csv = "name,city\n张三,北京\n";
        byte[] gbk = csv.getBytes(GB18030);
        try (Reader reader = CsvCharsetDetector.openAutoDetectReader(new ByteArrayInputStream(gbk), null)) {
            assertEquals(csv, readAll(reader));
        }
    }

    @Test
    void explicitEncodingIsRespected() throws Exception {
        String csv = "name\n张三\n";
        byte[] gbk = csv.getBytes(GB18030);
        try (Reader reader = CsvCharsetDetector.openAutoDetectReader(
                new ByteArrayInputStream(gbk), "GB18030")) {
            assertEquals(csv, readAll(reader));
        }
    }

    private static String readAll(Reader reader) throws Exception {
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[1024];
        int n;
        while ((n = reader.read(buf)) != -1) {
            sb.append(buf, 0, n);
        }
        return sb.toString();
    }
}
