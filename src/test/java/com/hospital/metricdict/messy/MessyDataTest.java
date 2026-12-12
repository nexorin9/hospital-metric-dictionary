package com.hospital.metricdict.messy;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 脏数据鲁棒性用例。
 *
 * <p>覆盖的是厂商导出表里真实出现过的六类形态：编码混编、生僻字、引号转义、
 * 内嵌换行、重名列、字段数错位行，以及超长列名截断。
 * 每类都断言「可核对的结果」，而不是「没抛异常」。
 */
class MessyDataTest {

    private static final Charset GBK = Charset.forName("GBK");
    private static final Charset GB18030 = Charset.forName("GB18030");

    private static final String VIEW = "v_fee_detail_2024";
    private static final String SOURCE = "脱敏样例导出表";

    private static byte[] gb18030(String s) {
        return s.getBytes(GB18030);
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) {
            total += p.length;
        }
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    @Test
    @DisplayName("UTF-8 表头解析出正确中文列名，不产生乱码入库")
    void utf8HeaderParsedCleanly() {
        String csv = "列名,口径说明,样本值\n科室,含自费药,心血管内科\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        assertEquals(3, t.columnCount());
        assertEquals("列名", t.columns().get(0).rawName());
        assertEquals(StandardCharsets.UTF_8, t.encoding().fileCharset());
        assertFalse(t.encoding().mixedEncoding());
        for (ParsedColumn c : t.columns()) {
            assertFalse(c.rawName().contains("�"), "列名不得含替换字符：" + c.rawName());
            assertFalse(c.rawName().matches(".*[À-ÿ]{2,}.*"), "列名不得含典型乱码：" + c.rawName());
        }
        assertEquals("心血管内科", t.samplesOf(3).get(0));
    }

    @Test
    @DisplayName("GBK 导出表按 GBK 还原中文列名，不被当成 UTF-8 乱码")
    void gbkHeaderDecodedAsGbk() {
        byte[] csv = concat("列名,口径说明\n".getBytes(GBK), "科室,含自费药\n".getBytes(GBK));
        ParsedExportTable t = MessyCsvParser.parse(csv, VIEW, SOURCE);

        assertEquals(GBK, t.encoding().fileCharset(), "GBK 中文不应被 UTF-8 档误判");
        assertEquals(2, t.encoding().recordsDecodedAs(GBK));
        assertEquals("列名", t.columns().get(0).rawName());
        assertEquals("口径说明", t.columns().get(1).rawName());
        assertEquals("含自费药", t.samplesOf(2).get(0));
    }

    @Test
    @DisplayName("表头 GBK + 数据 UTF-8 的同一份文件按记录判编码，标记为混编")
    void mixedEncodingDetectedPerRecord() {
        byte[] csv = concat(
                "列名,口径说明,样本值\n".getBytes(GBK),
                "科室,含自费药,心血管内科\n".getBytes(StandardCharsets.UTF_8));
        ParsedExportTable t = MessyCsvParser.parse(csv, VIEW, SOURCE);

        assertTrue(t.encoding().mixedEncoding(), "一表两编码必须被标记");
        assertEquals(1, t.encoding().recordsDecodedAs(GBK));
        assertEquals(1, t.encoding().recordsDecodedAs(StandardCharsets.UTF_8));
        assertEquals("口径说明", t.columns().get(1).rawName());
        assertEquals("心血管内科", t.samplesOf(3).get(0), "UTF-8 数据行须按 UTF-8 还原，不能被 GBK 判掉");
    }

    @Test
    @DisplayName("GB18030 四字节生僻字科室名正确还原，不被 GBK 判成乱码")
    void rareCharacterSurvivesGb18030() {
        String rare = "㮷";  // GBK 装不下的扩展区汉字，GB18030 为四字节序列
        byte[] csv = concat((rare + ",口径说明\n").getBytes(GB18030), (rare + ",含自费药\n").getBytes(GB18030));
        ParsedExportTable t = MessyCsvParser.parse(csv, VIEW, SOURCE);

        assertEquals(GB18030, t.encoding().fileCharset(), "四字节序列不应被 GBK 档吞掉");
        assertEquals(rare, t.columns().get(0).rawName());
        assertFalse(t.columns().get(0).rawName().contains("�"));
    }

    @Test
    @DisplayName("三档编码都不成立时报可读错误并带行号，不按猜测编码入库")
    void undetectableEncodingFailsWithRowNumber() {
        // 0x81 未成对、且不属于任何 GBK/GB18030 合法序列的孤立字节
        byte[] csv = concat("列名,口径\n".getBytes(StandardCharsets.UTF_8),
                new byte[]{(byte) 0x81, (byte) 0x81, (byte) 0xFF, (byte) 0xFE, (byte) 0x8F});
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> MessyCsvParser.parse(csv, VIEW, SOURCE));

        assertEquals(DictionaryErrorCode.CSV_ENCODING_UNDETECTABLE, e.errorCode());
        assertTrue(e.getMessage().contains("第 2 行"), "错误须可定位行号：" + e.getMessage());
        assertTrue(e.getMessage().contains("拒绝按猜测编码解码入库"));
    }

    @Test
    @DisplayName("UTF-16 字节序标记直接报可读错误，不做半吊子解码")
    void utf16BomRejected() {
        byte[] csv = concat(new byte[]{(byte) 0xFF, (byte) 0xFE}, "列名\n".getBytes(StandardCharsets.UTF_16LE));
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> MessyCsvParser.parse(csv, VIEW, SOURCE));

        assertEquals(DictionaryErrorCode.CSV_ENCODING_UNDETECTABLE, e.errorCode());
        assertTrue(e.getMessage().contains("UTF-8 重新导出"));
    }

    @Test
    @DisplayName("UTF-8 BOM 被摘掉，首列列名不带不可见前缀")
    void utf8BomStripped() {
        byte[] csv = concat(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                "列名,口径说明\n科室,含自费药\n".getBytes(StandardCharsets.UTF_8));
        ParsedExportTable t = MessyCsvParser.parse(csv, VIEW, SOURCE);

        assertTrue(t.encoding().bom().present());
        assertEquals("列名", t.columns().get(0).rawName());
        assertFalse(t.columns().get(0).rawName().startsWith("﻿"));
    }

    @Test
    @DisplayName("引号转义与内嵌逗号正确解析，字段不被腰斩")
    void quotedFieldsWithEscapedQuoteAndComma() {
        String csv = "列名,口径说明,样本值\n"
                + "计费单位,\"含 \"\"双引号\"\" 与逗号\",血清\n"
                + "标本类别,含逗号，例如尿,尿沉渣\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        assertEquals(3, t.columnCount());
        assertEquals(0, t.skippedRows());
        assertTrue(t.samplesOf(3).contains("血清"));
        assertTrue(t.samplesOf(3).contains("尿沉渣"), "内嵌逗号不得把一条记录切成两条");
        assertTrue(t.samplesOf(2).contains("含 \"双引号\" 与逗号"),
                "引号转义须还原成单个双引号：" + t.samplesOf(2));
    }

    @Test
    @DisplayName("引号内真实换行不拆记录，行号可定位")
    void embeddedNewlineInsideQuotesDoesNotSplitRecord() {
        String csv = "列名,口径说明\n科室,\"含自费药，指患者自付部分\n不含医保支付部分\"\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        assertEquals(2, t.columnCount());
        assertEquals(0, t.skippedRows(), "引号内换行不得被当成一条错位行：" + t.skips());
        assertEquals("含自费药，指患者自付部分\n不含医保支付部分", t.samplesOf(2).get(0),
                "引号内换行应原样留在字段值里");
    }

    @Test
    @DisplayName("引号未闭合的行按脏行跳过并留行号，错误信息不因降级为跳过而丢失")
    void unclosedQuoteReportsRowNumber() {
        String csv = "列名,口径说明\n科室,\"含自费药，未闭合\n收费单位,含检查费\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        assertEquals(1, t.skippedRows(), "未闭合引号的行须跳过并计数：" + t.skips());
        RowSkip skip = t.skips().get(0);
        assertEquals(RowSkipReason.UNCLOSED_QUOTE, skip.reason(),
                "跳过的理由须是「引号未闭合」，不能笼统报成字段数不符");
        assertEquals(2, skip.startLine(), "跳过须指明是哪一行");
        assertTrue(skip.detail().contains("第 2 行"),
                "原始解析错误须保留可定位行号：" + skip.detail());
        assertTrue(skip.detail().contains("引号未闭合"), "原始解析错误须保留原因：" + skip.detail());
    }

    @Test
    @DisplayName("整条记录只有表头时的引号未闭合，直接报错而不是产出空列清单")
    void unclosedQuoteOnHeaderRowIsFatal() {
        // 表头行自己就断了，后面的记录已被并进同一条，切不出列清单——这种情况不做降级
        String csv = "\"列名,口径说明,未闭合\n科室,含自费药,血清\n";
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> MessyCsvParser.parseText(csv, VIEW, SOURCE));

        assertEquals(DictionaryErrorCode.CSV_ROW_MALFORMED, e.errorCode());
        assertTrue(e.getMessage().contains("第 1 行"), "错误须带行号：" + e.getMessage());
        assertTrue(e.getMessage().contains("引号未闭合"), e.getMessage());
    }

    @Test
    @DisplayName("重名列两列都保留并标注冲突，不静默覆盖先到者")
    void duplicateColumnNamesAnnotatedNotOverwritten() {
        String csv = "序号,金额,金额,口径说明\n"
                + "1,1200.50,860.00,自费口径\n"
                + "2,1300.00,900.00,医保支付口径\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        assertEquals(4, t.columnCount(), "重名列不得被去重成一列");
        assertEquals("序号", t.columns().get(0).rawName());
        assertEquals("金额", t.columns().get(1).rawName());
        assertEquals("金额", t.columns().get(2).rawName());

        // 重名两列各自收自己的样例值：先到者的数据不得被后来者覆盖
        assertEquals(List.of("1200.50", "1300.00"), t.samplesOf(2),
                "先到者的样例值不得被后来者覆盖");
        assertEquals(List.of("860.00", "900.00"), t.samplesOf(3));
        assertEquals(List.of("自费口径", "医保支付口径"), t.samplesOf(4));

        assertEquals(1, t.conflicts().size(), "两个同名『金额』只应产生一条冲突记录");
        DuplicateConflict c = t.conflicts().get(0);
        assertEquals(3, c.colOrdinal());
        assertEquals(2, c.duplicateOf());
        assertEquals(0, t.columns().get(0).duplicateOf(), "首现列自身不得标为重名");
        assertEquals(0, t.columns().get(1).duplicateOf(), "首现列自身不得标为重名");
        assertEquals(2, t.columns().get(2).duplicateOf());
    }

    @Test
    @DisplayName("空行与字段数错位行都跳过并计数，skippedRows 与实际一致")
    void blankAndMisalignedRowsSkippedAndCounted() {
        String csv = "列名,口径说明,样本值\n"
                + "科室,含自费药,心血管内科\n"
                + "\n"
                + "   \n"
                + "金额,自费口径\n"
                + "标本类别,含尿,尿\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        assertEquals(3, t.skippedRows(), "两条空行 + 一条字段数不符：" + t.skips());
        assertEquals(2, t.skips().stream().filter(s -> s.reason() == RowSkipReason.BLANK_ROW).count());
        assertEquals(1, t.skips().stream()
                .filter(s -> s.reason() == RowSkipReason.FIELD_COUNT_MISMATCH).count());
        assertTrue(t.summary().contains("跳过 3 行"));
        assertEquals("心血管内科", t.samplesOf(3).get(0));
        assertEquals("尿", t.samplesOf(3).get(1));
    }

    @Test
    @DisplayName("超长列名按码点截断并留痕，截断长度与原长度均可查")
    void overlongColumnNameTruncatedWithTraceableRecord() {
        // 截断只作用于表头列名——厂商导出表里超长的始终是列名（视图别名 + 口径全称），
        // 数据格里的长文本是口径正文，截掉就等于把口径本身弄丢了
        String longName = "科室".repeat(40);  // 80 个码点，超过 64 上限
        String csv = "序号," + longName + "\n1,含自费药\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        assertEquals(1, t.truncations().size());
        TruncationRecord tr = t.truncations().get(0);
        assertEquals(2, tr.colOrdinal());
        assertEquals(CsvLimits.MAX_COLUMN_NAME_CODE_POINTS, tr.truncatedLength());
        assertEquals(80, tr.originalLength());
        assertEquals(16, tr.droppedCodePoints());
        assertEquals(CsvLimits.MAX_COLUMN_NAME_CODE_POINTS,
                t.columns().get(1).rawName().codePointCount(0, t.columns().get(1).rawName().length()));
        assertTrue(t.columns().get(1).truncated());
        assertTrue(tr.describe().contains("原长 80"));
    }

    @Test
    @DisplayName("截断不切断代理对（生僻字按码点算长度）")
    void truncationKeepsSurrogatePairsIntact() {
        String rare = "𠀀";  // 扩展 B 区汉字：UTF-16 下占 2 个 char、1 个码点
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            sb.append(rare);
        }
        String csv = "序号," + sb + "\n1,含自费药\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        String kept = t.columns().get(1).rawName();
        assertEquals(CsvLimits.MAX_COLUMN_NAME_CODE_POINTS, kept.codePointCount(0, kept.length()));
        assertEquals(2 * CsvLimits.MAX_COLUMN_NAME_CODE_POINTS, kept.length(),
                "代理对按 2 个 char 展开，说明确实按码点而非 char 计数");
        assertFalse(Character.isHighSurrogate(kept.charAt(kept.length() - 1)),
                "截断不得落在代理对中间");
        assertEquals(0x20000, kept.codePointAt(0), "生僻字应原样保留");
        assertEquals(80, t.truncations().get(0).originalLength());
    }

    @Test
    @DisplayName("样例集解析：引号、换行、空值、重名、错位行一次走通且不留痕丢失")
    void sampleMessyFixtureParsesEndToEnd() {
        ParsedExportTable t = MessyCsvParser.parseResource(
                "/sample-data/messy/export-messy-utf8.csv", VIEW);

        assertEquals(8, t.columnCount(), "样例集表头 8 列，一列都不能少：" + t.columns());
        assertEquals("序号", t.columns().get(0).rawName());

        // 重名『金额』：两列都在，各自收各自的样例值，先到者不被覆盖
        assertEquals(1, t.conflicts().size(), "样例集里的重名『金额』须被标注");
        DuplicateConflict dup = t.conflicts().get(0);
        assertEquals(4, dup.colOrdinal());
        assertEquals(3, dup.duplicateOf());
        assertEquals(0, t.columns().get(2).duplicateOf(), "先到的『金额』自身不得被标成重名");
        assertEquals(3, t.columns().get(3).duplicateOf());
        assertEquals(List.of("1200.50", "1300.00", "70.00"), t.samplesOf(3));
        assertEquals(List.of("860.00", "900.00", "55.00", "40.00"), t.samplesOf(4));

        // 超长列名：留痕可查，原长与截断长都在记录里
        assertEquals(1, t.truncations().size(), "样例集最后一列的超长列名须留痕");
        assertEquals(8, t.truncations().get(0).colOrdinal());
        assertEquals(80, t.truncations().get(0).originalLength());
        assertEquals(CsvLimits.MAX_COLUMN_NAME_CODE_POINTS,
                t.truncations().get(0).truncatedLength());

        // 脏行：两条空行 + 一条字段数不足
        assertEquals(3, t.skippedRows(), "两条空行 + 一条字段数不足：" + t.skips());
        assertEquals(2, t.skips().stream()
                .filter(s -> s.reason() == RowSkipReason.BLANK_ROW).count());
        assertEquals(1, t.skips().stream()
                .filter(s -> s.reason() == RowSkipReason.FIELD_COUNT_MISMATCH).count());

        assertNotNull(t.encoding().summary());
        for (ParsedColumn c : t.columns()) {
            assertFalse(c.rawName().isBlank(), "列名不得为空");
            assertFalse(c.rawName().contains("�"), "列名不得出现乱码替换符");
        }
    }

    @Test
    @DisplayName("错误消息不含绝对路径、不含凭据形态，且可判定为非敏感")
    void errorMessagesCarryNoAbsolutePathOrSecret() {
        byte[] csv = concat("列名,口径\n".getBytes(StandardCharsets.UTF_8),
                new byte[]{(byte) 0x81, (byte) 0x81, (byte) 0xFF, (byte) 0xFE, (byte) 0x8F});
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> MessyCsvParser.parse(csv, VIEW, SOURCE));

        String msg = e.getMessage();
        assertFalse(msg.matches(".*[A-Za-z]:\\\\.*"), "不得回显文件系统绝对路径：" + msg);
        assertFalse(msg.contains("/home/") || msg.contains("/Users/"), "不得回显绝对路径：" + msg);
        assertFalse(msg.matches(".*(?i)password|api[_-]?key|token.*"), "不得回显凭据：" + msg);
        assertFalse(e.messageLooksSensitive(), "错误消息不应被判定为敏感信息");
        assertTrue(msg.contains(SOURCE), "错误须指明是哪份表");
    }

    @Test
    @DisplayName("整表只有空白时报 CSV_HEADER_EMPTY，不产出空列清单")
    void blankFileReportsEmptyHeader() {
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> MessyCsvParser.parseText("\n   \n\n", VIEW, SOURCE));

        assertEquals(DictionaryErrorCode.CSV_HEADER_EMPTY, e.errorCode());
    }

    @Test
    @DisplayName("字段数超上限的行按错位跳过并留行号，不截断入库")
    void tooManyFieldsRowSkippedNotTruncated() {
        StringBuilder sb = new StringBuilder("列名,口径说明\n");
        StringBuilder row = new StringBuilder("脏行,");
        for (int i = 0; i < CsvLimits.MAX_FIELDS_PER_ROW + 5; i++) {
            row.append("x").append(i).append(',');
        }
        sb.append(row).append('\n');
        sb.append("科室,含自费药\n");

        ParsedExportTable t = MessyCsvParser.parseText(sb.toString(), VIEW, SOURCE);
        assertEquals(2, t.columnCount(), "超长行不得撑大列清单");
        assertEquals(1, t.skippedRows());
        assertEquals(2, t.skips().get(0).startLine());
        assertEquals(RowSkipReason.TOO_MANY_FIELDS, t.skips().get(0).reason());
        assertEquals("科室", t.samplesOf(1).get(0), "超长行之后的正常行仍须被采信");
    }

    @Test
    @DisplayName("字段级脏行只跳过自身，不影响其余行与样例收集")
    void oneBadRowDoesNotAbortTable() {
        String csv = "列名,口径说明,样本值\n"
                + "科室,含自费药,心血管内科\n"
                + "标本类别,含尿,尿沉渣\n"
                + "坏行,\"未闭合引号\n";
        ParsedExportTable t = MessyCsvParser.parseText(csv, VIEW, SOURCE);

        assertEquals(3, t.columnCount());
        assertEquals(1, t.skippedRows());
        assertEquals(4, t.skips().get(0).startLine(), "跳过须指明是哪一行");
        assertEquals(RowSkipReason.UNCLOSED_QUOTE, t.skips().get(0).reason(),
                "坏行是引号未闭合，不是字段数对不上——归错类就查不到导出程序的毛病了");
        assertEquals("心血管内科", t.samplesOf(3).get(0));
        assertEquals("尿沉渣", t.samplesOf(3).get(1));
        assertEquals(0, t.conflicts().size());
    }

    @Test
    @DisplayName("每列样例值上限 20 条，超出不追加也不报错")
    void sampleBucketCapped() {
        StringBuilder sb = new StringBuilder("列名,样本值\n");
        for (int i = 0; i < 30; i++) {
            sb.append("金额,").append(i).append('\n');
        }
        ParsedExportTable t = MessyCsvParser.parseText(sb.toString(), VIEW, SOURCE);

        List<String> samples = t.samplesOf(2);
        assertEquals(MessyCsvParser.MAX_SAMPLES_PER_COLUMN, samples.size());
        assertEquals("0", samples.get(0));
    }
}