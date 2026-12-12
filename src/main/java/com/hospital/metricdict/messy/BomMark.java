package com.hospital.metricdict.messy;

import java.nio.charset.Charset;

/**
 * 字节序标记探测结论。
 *
 * <p>厂商导出表里 BOM 的作用只有一个：告诉解码器「这份文件按哪种编码写出来的」。
 * 它本身不是数据，解析前必须摘掉，否则每一行第一个列名都会带一个不可见前缀，
 * 归一化之后看起来一样，实际等值比较和人工核对都会莫名其妙对不上。
 *
 * @param label       人可读说明，进探测结论，不进错误消息里的原始字节
 * @param charset     BOM 声明的字符集；{@link #none()} 时为 {@code null}
 * @param byteLength  BOM 字节数；{@link #none()} 时为 0
 */
public record BomMark(String label, Charset charset, int byteLength) {

    public static BomMark none() {
        return new BomMark("无字节序标记", null, 0);
    }

    public boolean present() {
        return byteLength > 0;
    }
}
