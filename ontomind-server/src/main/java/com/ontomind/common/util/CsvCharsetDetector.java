package com.ontomind.common.util;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 文本文件（尤其 CSV）编码探测工具。
 *
 * 背景：中文 Windows Excel「另存为 CSV」默认使用 GBK/ANSI 编码，若按 UTF-8 读取
 * 中文会变成乱码（U+FFFD �）。Java 标准库无编码探测能力，此处实现轻量级探测：
 * BOM 优先 → 严格 UTF-8 解码测试 → 失败回退 GB18030（GBK/GB2312 超集）。
 */
public final class CsvCharsetDetector {

    private CsvCharsetDetector() {}

    /** 探测采样字节数：中文表头通常在文件开头，64KB 足够覆盖。 */
    private static final int SAMPLE_BYTES = 64 * 1024;

    /** GB18030 是 GBK/GB2312 的超集，覆盖中文 Windows Excel 导出 CSV 的默认 ANSI 编码。 */
    public static final Charset GB18030 = Charset.forName("GB18030");

    /**
     * 根据字节内容探测编码：
     * <ol>
     *   <li>BOM：UTF-8 / UTF-16LE / UTF-16BE</li>
     *   <li>无 BOM 时严格 UTF-8 解码测试，成功则 UTF-8</li>
     *   <li>失败回退 GB18030</li>
     * </ol>
     */
    public static Charset detect(byte[] bytes) {
        if (startsWith(bytes, (byte) 0xEF, (byte) 0xBB, (byte) 0xBF)) {
            return StandardCharsets.UTF_8;
        }
        if (startsWith(bytes, (byte) 0xFF, (byte) 0xFE)) {
            return StandardCharsets.UTF_16LE;
        }
        if (startsWith(bytes, (byte) 0xFE, (byte) 0xFF)) {
            return StandardCharsets.UTF_16BE;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(ByteBuffer.wrap(bytes));
            return StandardCharsets.UTF_8;
        } catch (CharacterCodingException e) {
            return GB18030;
        }
    }

    /**
     * 打开一个按探测编码解码的字符流。仅在未显式指定编码时自动探测。
     *
     * @param in 原始字节流（由调用方负责关闭）
     * @param configuredEncoding 显式编码，为空则自动探测
     */
    public static Reader openAutoDetectReader(InputStream in, String configuredEncoding) throws IOException {
        if (configuredEncoding != null && !configuredEncoding.isBlank()) {
            return new InputStreamReader(in, Charset.forName(configuredEncoding));
        }
        // 探测：peek 采样字节后回退，不消耗原始流
        PushbackInputStream pushback = new PushbackInputStream(new BufferedInputStream(in), SAMPLE_BYTES);
        byte[] sample = new byte[SAMPLE_BYTES];
        int total = 0;
        int n;
        while (total < SAMPLE_BYTES && (n = pushback.read(sample, total, SAMPLE_BYTES - total)) != -1) {
            total += n;
        }
        if (total > 0) {
            pushback.unread(sample, 0, total);
        }
        return new InputStreamReader(pushback, detect(Arrays.copyOf(sample, total)));
    }

    private static boolean startsWith(byte[] bytes, byte... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }
}
