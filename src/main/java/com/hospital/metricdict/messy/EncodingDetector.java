package com.hospital.metricdict.messy;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 导出表编码探测器。
 *
 * <p>院内厂商导出的表头，GBK 与 UTF-8 混编是常态而不是例外：同一个目录下
 * 一批报表是 GBK（老的统计程序导出），另一批是 UTF-8；更麻烦的是<b>同一份文件里</b>
 * 表头行是 GBK、数据行是 UTF-8——业务系统先用 GBK 拼表头模板，
 * 后来换了导出组件只改了数据部分。所以探测不是「给整份文件定一个编码」，
 * 而是<b>按记录逐条判定</b>。
 *
 * <p>判定级联（全部为严格解码，任何一处非法即整条不通过）：
 * <ol>
 *   <li><b>UTF-8</b>：BOM 声明的编码优先级最高，但仍然逐条复核，不因为有 BOM 就信全文；</li>
 *   <li><b>GBK</b>：厂商导出主流形态；</li>
 *   <li><b>GB18030</b>：GBK 超集。落到这一档的原因是生僻字——
 *       GBK 装不下的字（如 U+20BB7 这类扩展区汉字）在 GB18030 里是四字节序列，
 *       其第二字节落在 0x30–0x39，不在 GBK 的合法次字节区间内，
 *       严格解码必然失败并自动落到本档，于是生僻字能被正确还原而不是变成问号。</li>
 * </ol>
 *
 * <p>三档都不通过时报 {@link DictionaryErrorCode#CSV_ENCODING_UNDETECTABLE}，
 * <b>不按 UTF-8 试读一遍就入库</b>——那等于把乱码当成列名写进字典台账，
 * 之后每一次对照失败都要回头查「这个列名到底从哪来的」。
 *
 * <p>另一条硬约束：错误消息里只出现行号与逻辑来源名（{@code sourceName}），
 * 不出现文件系统绝对路径，也不回显原始字节。
 */
public final class EncodingDetector {

    /** 探测级联顺序：UTF-8 → GBK → GB18030。 */
    private static final Charset[] CASCADE = {
            StandardCharsets.UTF_8, Charset.forName("GBK"), Charset.forName("GB18030")
    };

    private EncodingDetector() {
    }

    /** 单条记录的解码结论。 */
    public record ResolvedEncoding(Charset charset, String rule) {
    }

    /**
     * 探测字节序标记。UTF-16 / UTF-32 的 BOM 直接报可读错误：
     * 本产品只接受 UTF-8 / GBK / GB18030 这三种单/双字节编码，
     * 让信息科按 UTF-8 重新导出，比在产品里塞一套 UTF-16 解码更省事也更可控。
     */
    public static BomMark detectBom(byte[] raw, String sourceName) {
        if (raw == null || raw.length < 2) {
            return BomMark.none();
        }
        if (startsWith(raw, new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF})) {
            return new BomMark("UTF-8 字节序标记", StandardCharsets.UTF_8, 3);
        }
        if (startsWith(raw, new byte[]{(byte) 0xFF, (byte) 0xFE})
                || startsWith(raw, new byte[]{(byte) 0xFE, (byte) 0xFF})) {
            throw new DictionaryException(DictionaryErrorCode.CSV_ENCODING_UNDETECTABLE,
                    "导出表 '%s' 以 UTF-16 字节序标记开头，本产品只接受 UTF-8 / GBK / GB18030，"
                            + "请信息科或厂商按 UTF-8 重新导出后再上传；本次未按任何编码解码入库",
                    sourceName);
        }
        if (startsWith(raw, new byte[]{(byte) 0x00, (byte) 0x00, (byte) 0xFE, (byte) 0xFF})
                || startsWith(raw, new byte[]{(byte) 0xFF, (byte) 0xFE, 0x00, 0x00})) {
            throw new DictionaryException(DictionaryErrorCode.CSV_ENCODING_UNDETECTABLE,
                    "导出表 '%s' 以 UTF-32 字节序标记开头，本产品只接受 UTF-8 / GBK / GB18030，"
                            + "请信息科或厂商按 UTF-8 重新导出后再上传；本次未按任何编码解码入库",
                    sourceName);
        }
        return BomMark.none();
    }

    /** 摘掉 BOM 字节。BOM 不存在时原样返回同一数组引用（只读使用）。 */
    public static byte[] stripBom(byte[] raw, BomMark bom) {
        if (!bom.present()) {
            return raw;
        }
        byte[] out = new byte[raw.length - bom.byteLength()];
        System.arraycopy(raw, bom.byteLength(), out, 0, out.length);
        return out;
    }

    /**
     * 逐条记录判定编码。{@code startLine} 是该记录的首行行号（1 起），
     * 判定失败时报错用得上——表头行错了和第 800 行错了，处理方式完全不同。
     */
    public static ResolvedEncoding resolveRecord(byte[] recordBytes, int startLine, String sourceName) {
        for (Charset cs : CASCADE) {
            try {
                strictDecode(recordBytes, cs);
                return new ResolvedEncoding(cs, cs.name() + " 严格解码通过（本行可按该编码无损还原）");
            } catch (CharacterCodingException ignored) {
                // 这一档不成立就落到下一档；三级全败由下方统一报可读错误
            }
        }
        throw new DictionaryException(DictionaryErrorCode.CSV_ENCODING_UNDETECTABLE,
                "导出表 '%s' 第 %d 行编码探测失败：该行既不能按 UTF-8 解码，也不落在 GBK / GB18030 覆盖范围内；"
                        + "拒绝按猜测编码解码入库（乱码列名一旦入库，后续对照全部失真且无法回溯）",
                sourceName, startLine);
    }

    /** 严格解码：非法字节序列与不可映射字符都报失败，绝不替换成 {@code ?} 或 U+FFFD。 */
    public static String strictDecode(byte[] bytes, Charset charset) throws CharacterCodingException {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(bytes)).toString();
    }

    /** 按已判定的编码做解码；调用方须先 {@link #resolveRecord} 判过。 */
    public static String decode(byte[] bytes, Charset charset) {
        try {
            return strictDecode(bytes, charset);
        } catch (CharacterCodingException e) {
            throw new DictionaryException(DictionaryErrorCode.CSV_ENCODING_UNDETECTABLE,
                    "导出表按 %s 严格解码失败，拒绝按替换字符解码入库（避免乱码列名进字典台账）", charset.name(), e);
        }
    }

    private static boolean startsWith(byte[] raw, byte[] prefix) {
        if (raw.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (raw[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }
}
