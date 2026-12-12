package com.hospital.metricdict.messy;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.ArrayList;
import java.util.List;

/**
 * 单条记录的字段解析（RFC 4180 子集）。
 *
 * <p>支持厂商导出里真正会出现的四种写法：
 * <ul>
 *   <li>双引号包裹的字段，内含逗号；</li>
 *   <li>双引号转义自身（{@code ""}）；</li>
 *   <li>引号内的真实换行（与 {@link CsvRecordSplitter} 配合）；</li>
 *   <li>字段两侧的空格被视为<b>数据的一部分</b>（只有引号内的内容才做 trim）——
 *       因为列名里那个尾随空格恰恰是「这张表对不上」的原因之一，
 *       在解析阶段就悄悄 trim 掉，等于把要查的线索擦了。</li>
 * </ul>
 *
 * <p>引号不闭合时抛 {@link DictionaryErrorCode#CSV_ROW_MALFORMED} 并<b>带行号</b>，
 * 因为脏行定位靠的是行号，不是靠把整行内容贴进错误消息。
 */
public final class CsvRowParser {

    private CsvRowParser() {
    }

    /** 解析一条已解码的记录文本。 */
    public static List<String> parseFields(String recordText, CsvRecord record, String sourceName) {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean fieldWasQuoted = false;
        int i = 0;
        int n = recordText.length();

        while (i < n) {
            char c = recordText.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && recordText.charAt(i + 1) == '"') {
                        field.append('"');
                        i += 2;
                        continue;
                    }
                    inQuotes = false;
                    i++;
                    continue;
                }
                field.append(c);
                i++;
                continue;
            }
            if (c == '"') {
                // 只有位于字段起始位置的开引号才开启引号区，否则按字面处理
                if (field.length() == 0) {
                    inQuotes = true;
                    fieldWasQuoted = true;
                    i++;
                    continue;
                }
                field.append(c);
                i++;
                continue;
            }
            if (c == ',') {
                fields.add(fieldWasQuoted ? field.toString() : field.toString().trim());
                if (fields.size() > CsvLimits.MAX_FIELDS_PER_ROW) {
                    throw new DictionaryException(DictionaryErrorCode.CSV_TOO_MANY_FIELDS,
                            "导出表 '%s' 第 %d 行字段数超过上限 %d，判定为非本产品可处理的导出表；"
                                    + "本次不截断入库，避免半张表进字典台账",
                            sourceName, record.startLine(), CsvLimits.MAX_FIELDS_PER_ROW);
                }
                field.setLength(0);
                fieldWasQuoted = false;
                i++;
                continue;
            }
            field.append(c);
            i++;
        }

        if (inQuotes) {
            throw new DictionaryException(DictionaryErrorCode.CSV_ROW_MALFORMED,
                    "导出表 '%s' 第 %d 行引号未闭合：该行以半条记录结束，无法判断字段边界；"
                            + "拒绝按猜测边界入库（列名被腰斩后无从追溯）",
                    sourceName, record.startLine());
        }
        fields.add(fieldWasQuoted ? field.toString() : field.toString().trim());
        if (fields.size() > CsvLimits.MAX_FIELDS_PER_ROW) {
            throw new DictionaryException(DictionaryErrorCode.CSV_TOO_MANY_FIELDS,
                    "导出表 '%s' 第 %d 行字段数超过上限 %d，判定为非本产品可处理的导出表；"
                            + "本次不截断入库，避免半张表进字典台账",
                    sourceName, record.startLine(), CsvLimits.MAX_FIELDS_PER_ROW);
        }
        return fields;
    }
}