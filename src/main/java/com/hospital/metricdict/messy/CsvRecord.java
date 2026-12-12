package com.hospital.metricdict.messy;

import java.util.Arrays;

/**
 * 一条 CSV 记录的原始字节切片。
 *
 * <p>刻意保留为字节而不是字符串：编码判定必须在<b>字节层</b>做，
 * 先按某个编码解开再回头猜「刚才解的对不对」是做不到的——
 * GBK 的中文解开成乱码之后，已经没有任何信息能证明它原本是什么编码。
 *
 * @param bytes     记录字节，不含行尾符，不含 BOM
 * @param startLine 首行行号（1 起）
 * @param endLine   尾行行号（字段内换行时大于 startLine）
 */
public record CsvRecord(byte[] bytes, int startLine, int endLine) {

    public CsvRecord {
        bytes = Arrays.copyOf(bytes, bytes.length);
    }

    /** 是否只由空格与制表符组成（判空行用；空行仍计入 skippedRows 的行号定位）。 */
    public boolean isBlank() {
        for (byte b : bytes) {
            if (b != ' ' && b != '\t') {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "CsvRecord[lines=" + startLine + "-" + endLine + ", bytes=" + bytes.length + "]";
    }
}