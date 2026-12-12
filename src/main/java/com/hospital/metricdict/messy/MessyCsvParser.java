package com.hospital.metricdict.messy;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.ColumnNameNormalizer;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 厂商导出表（脏数据版）解析入口。
 *
 * <p>处理顺序是刻意排的，每一步都在补一类真实脏数据：
 * <ol>
 *   <li><b>BOM</b>：摘掉。留着的话每行第一个列名都带不可见前缀，
 *       归一化之后看着一样，人工核对却总觉得哪儿不对；</li>
 *   <li><b>按记录切分</b>：引号内的换行不切（{@link CsvRecordSplitter}）；</li>
 *   <li><b>逐记录判编码</b>：UTF-8 → GBK → GB18030 严格级联（{@link EncodingDetector}），
 *       三档全败报可读错误；</li>
 *   <li><b>字段解析</b>：引号转义与内嵌逗号（{@link CsvRowParser}）；</li>
 *   <li><b>列名截断</b>：按 Unicode 码点截，不切代理对，且每次截断留痕；</li>
 *   <li><b>重名检测</b>：后出现者标注 {@code duplicateOf}，不覆盖先到者；</li>
 *   <li><b>脏行跳过</b>：空行与字段数不符的行都计入 {@code skippedRows}，并逐条留原因。</li>
 * </ol>
 *
 * <p>贯穿全流程的一条纪律：<b>宁可显式失败，也不把猜出来的内容写进字典台账</b>。
 * 乱码列名、错位行、被腰斩的长列名，任何一个悄悄入库，之后每一次「口径对不上」
 * 都要回头翻这份表，且往往翻不出来。
 */
public final class MessyCsvParser {

    /** 每列保留的样例值上限，与 {@code ExportColumn.MAX_SAMPLE_PER_COLUMN} 保持一致。 */
    public static final int MAX_SAMPLES_PER_COLUMN = 20;

    private MessyCsvParser() {
    }

    /** 从字节解析。{@code sourceName} 是逻辑来源名，只进界面与错误消息，不含绝对路径。 */
    public static ParsedExportTable parse(byte[] raw, String viewName, String sourceName) {
        BomMark bom = EncodingDetector.detectBom(raw, sourceName);
        byte[] body = EncodingDetector.stripBom(raw, bom);
        List<CsvRecord> records = CsvRecordSplitter.split(body);

        List<RowSkip> skips = new ArrayList<>();
        List<TruncationRecord> truncations = new ArrayList<>();
        List<DuplicateConflict> conflicts = new ArrayList<>();
        Map<String, Integer> perCharset = new LinkedHashMap<>();
        Map<String, String> rules = new LinkedHashMap<>();

        // 表头：第一条非空记录。表头自己就是空行的话，说明这份表没法用
        CsvRecord headerRecord = null;
        List<String> headerFields = null;
        for (CsvRecord rec : records) {
            if (rec.isBlank()) {
                continue;
            }
            headerRecord = rec;
            headerFields = decodeFields(rec, sourceName, perCharset, rules);
            break;
        }
        if (headerRecord == null) {
            throw new DictionaryException(DictionaryErrorCode.CSV_HEADER_EMPTY,
                    "导出表 '%s' 没有可用表头：整份文件为空或只有空白行，"
                            + "请确认导出的是「含表头」的视图而不是空结果集", sourceName);
        }

        // 列名：截断留痕 + 重名标注
        List<ParsedColumn> columns = new ArrayList<>();
        Map<String, Integer> firstOccurrence = new LinkedHashMap<>();
        List<List<String>> sampleBuckets = new ArrayList<>();

        for (int i = 0; i < headerFields.size(); i++) {
            int ordinal = i + 1;
            String rawName = headerFields.get(i);
            String effective = rawName;
            boolean truncated = false;
            int codePoints = rawName.codePointCount(0, rawName.length());
            if (codePoints > CsvLimits.MAX_COLUMN_NAME_CODE_POINTS) {
                int end = rawName.offsetByCodePoints(0, CsvLimits.MAX_COLUMN_NAME_CODE_POINTS);
                effective = rawName.substring(0, end);
                truncated = true;
                truncations.add(new TruncationRecord(viewName, ordinal, effective,
                        effective.codePointCount(0, effective.length()), codePoints,
                        CsvLimits.MAX_COLUMN_NAME_CODE_POINTS,
                        "按码点截断，未切断代理对；原名可在导出表原件中按列序号查回"));
            }
            String key = ColumnNameNormalizer.key(effective);
            int duplicateOf = firstOccurrence.getOrDefault(key, 0);
            if (duplicateOf == 0) {
                firstOccurrence.put(key, ordinal);
            } else {
                conflicts.add(new DuplicateConflict(ordinal, key, duplicateOf,
                        ColumnNameNormalizer.display(effective)));
            }
            columns.add(new ParsedColumn(ordinal, effective, key,
                    ColumnNameNormalizer.display(effective), duplicateOf, truncated));
            sampleBuckets.add(new ArrayList<>());
        }

        // 数据行：逐条判编码、解析、比对字段数、收样例
        boolean headerSeen = false;
        for (CsvRecord rec : records) {
            if (!headerSeen) {
                if (rec == headerRecord) {
                    headerSeen = true;
                }
                continue;
            }
            if (rec.isBlank()) {
                skips.add(new RowSkip(rec.startLine(), RowSkipReason.BLANK_ROW,
                        "该行只有空白，按空行跳过；行号已留痕，可回原件核对"));
                continue;
            }
            List<String> fields;
            try {
                fields = decodeFields(rec, sourceName, perCharset, rules);
            } catch (DictionaryException e) {
                // 字段级问题（引号未闭合、超字段数）在此转为跳过留痕而非中断整表：
                // 一条脏行不该让另外 800 行有效口径全部作废
                if (e.errorCode() == DictionaryErrorCode.CSV_ROW_MALFORMED
                        || e.errorCode() == DictionaryErrorCode.CSV_TOO_MANY_FIELDS) {
                    RowSkipReason reason;
                    if (e.errorCode() == DictionaryErrorCode.CSV_TOO_MANY_FIELDS) {
                        reason = RowSkipReason.TOO_MANY_FIELDS;
                    } else if (e.errorCode() == DictionaryErrorCode.CSV_ROW_MALFORMED) {
                        reason = RowSkipReason.UNCLOSED_QUOTE;
                    } else {
                        reason = RowSkipReason.FIELD_COUNT_MISMATCH;
                    }
                    skips.add(new RowSkip(rec.startLine(), reason, e.getMessage()));
                    continue;
                }
                throw e;
            }
            if (fields.size() != columns.size()) {
                skips.add(new RowSkip(rec.startLine(), RowSkipReason.FIELD_COUNT_MISMATCH,
                        "表头 " + columns.size() + " 列，本行 " + fields.size()
                                + " 列，判定为错位或拼接失败；未按任一侧猜测对齐"));
                continue;
            }
            for (int i = 0; i < fields.size(); i++) {
                List<String> bucket = sampleBuckets.get(i);
                if (bucket.size() < MAX_SAMPLES_PER_COLUMN) {
                    String v = fields.get(i);
                    if (!v.isBlank()) {
                        bucket.add(v);
                    }
                }
            }
        }

        EncodingDetection detection = new EncodingDetection(
                dominantCharset(perCharset), bom, perCharset.size() > 1,
                perCharset, rules, perCharset.values().stream().mapToInt(Integer::intValue).sum());
        return new ParsedExportTable(viewName, sourceName, columns, sampleBuckets,
                skips, truncations, conflicts, detection);
    }

    /** 便捷入口：从已解码的 UTF-8 文本解析（用于已确定编码的场景与演示样例）。 */
    public static ParsedExportTable parseText(String csvText, String viewName, String sourceName) {
        return parse(csvText.getBytes(java.nio.charset.StandardCharsets.UTF_8), viewName, sourceName);
    }

    /** 从 classpath 资源读取并解析（用输入流的字节，不经字符解码中转）。 */
    public static ParsedExportTable parseResource(String classpathResource, String viewName) {
        byte[] bytes;
        try (var in = MessyCsvParser.class.getResourceAsStream(classpathResource)) {
            if (in == null) {
                throw new DictionaryException(DictionaryErrorCode.CSV_HEADER_EMPTY,
                        "样例导出表资源 '%s' 未随包发布，请确认示例数据是否被清理任务误删", classpathResource);
            }
            bytes = in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new DictionaryException(DictionaryErrorCode.CSV_HEADER_EMPTY,
                    "样例导出表资源 '%s' 读取失败（%s），未按空表处理",
                    classpathResource, e.getClass().getSimpleName(), e);
        }
        return parse(bytes, viewName, classpathResource);
    }

    /** 逐记录判编码并解出字段。 */
    private static List<String> decodeFields(CsvRecord rec, String sourceName,
                                            Map<String, Integer> perCharset,
                                            Map<String, String> rules) {
        EncodingDetector.ResolvedEncoding resolved =
                EncodingDetector.resolveRecord(rec.bytes(), rec.startLine(), sourceName);
        Charset cs = resolved.charset();
        perCharset.merge(cs.name(), 1, Integer::sum);
        rules.putIfAbsent(cs.name(), resolved.rule());
        String text = EncodingDetector.decode(rec.bytes(), cs);
        return CsvRowParser.parseFields(text, rec, sourceName);
    }

    /** 记录数最多的那个字符集作为整表主编码。 */
    private static Charset dominantCharset(Map<String, Integer> perCharset) {
        String best = null;
        int bestCount = -1;
        for (Map.Entry<String, Integer> e : perCharset.entrySet()) {
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        return best == null ? null : Charset.forName(best);
    }
}