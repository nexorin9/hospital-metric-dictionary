package com.hospital.metricdict.messy;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 按记录（而不是按行）切分 CSV 字节流。
 *
 * <p>为什么要按记录切：厂商导出的口径说明里常有换行，例如
 * {@code "口径说明：含自费药，指患者自付部分
 * 不含医保支付部分"}。按 {@code \n} 硬切会把一条记录劈成两条，
 * 后一条被当成「字段数对不上」的脏行跳过——列名就这么丢了，而且日志上完全看不出是切错了。
 *
 * <p>字节层扫描引号是安全的：双引号字节 {@code 0x22} 不可能出现在
 * GBK / GB18030 的双字节序列内部（次字节区间为 {@code 0x40–0x7E} 与 {@code 0x80–0xFE}），
 * 所以扫到的每一个 {@code 0x22} 都是真引号，不需要先知道编码。
 * 行尾同时兼容 {@code LF} 与 {@code CRLF}（Windows 上双击打开的 CSV 都是后者），
 * 引号内的 {@code CRLF} 只按一个换行计，避免行号漂移。
 */
public final class CsvRecordSplitter {

    private static final byte LF = 0x0A;
    private static final byte CR = 0x0D;
    private static final byte QUOTE = 0x22;

    private CsvRecordSplitter() {
    }

    /** 切分出全部记录；空字节数组返回空列表。 */
    public static List<CsvRecord> split(byte[] raw) {
        List<CsvRecord> records = new ArrayList<>();
        if (raw == null || raw.length == 0) {
            return records;
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        boolean inQuotes = false;
        int line = 1;
        int recordStartLine = 1;

        for (int i = 0; i < raw.length; i++) {
            byte b = raw[i];
            if (b == QUOTE) {
                inQuotes = !inQuotes;
                buf.write(b);
                continue;
            }
            // CRLF 视作一个行尾，无论在引号内还是引号外
            boolean isCrLf = b == CR && i + 1 < raw.length && raw[i + 1] == LF;
            if (!inQuotes && (isCrLf || b == LF || b == CR)) {
                if (isCrLf) {
                    i++;
                }
                records.add(new CsvRecord(buf.toByteArray(), recordStartLine, line));
                buf.reset();
                line++;
                recordStartLine = line;
                continue;
            }
            // 引号内的换行只推进「当前读到第几行」，不推进「记录从第几行开始」：
            // 一条记录的首行是它开头那一行，跨了几个换行都不改变它的起始行号。
            // 改这里会让「未闭合引号」这类脏行报到下一行的行号上，定位直接跑偏。
            buf.write(b);
            if (isCrLf) {
                i++;
                line++;
            } else if (b == LF || b == CR) {
                line++;
            }
        }
        byte[] tail = buf.toByteArray();
        if (tail.length > 0) {
            records.add(new CsvRecord(tail, recordStartLine, line));
        }
        return records;
    }
}