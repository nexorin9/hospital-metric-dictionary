package com.hospital.metricdict.impact;

/**
 * 变更影响清单的表格导出。
 *
 * <p>用 CSV 而不是自造格式：信息科与医保办拿到这张清单的下一站多半是贴进邮件附件
 * 或另存进台账，CSV 双击就能开。开头写 UTF-8 BOM 是因为 Windows 版 Excel 默认按
 * 本地编码读 CSV，不带 BOM 时「口径编码」这一列的中文会变成乱码——带 BOM 后
 * 评审的人打开就是对的，省掉一次「怎么又乱码了」的来回。
 *
 * <p>列的顺序按评审时的读法排：先看层级（这条牵得近不近），再看受影响的是谁、
 * 走的哪一类边、依据是什么，最后才是环内标注与阻断结论——真出了环，把整张表
 * 拉到底才看见警示就晚了，所以「是否环内」紧跟来源说明。
 */
public final class ImpactListExporter {

    /** 让 Windows 版 Excel 直接认 UTF-8，避免中文列名变乱码。 */
    static final String UTF8_BOM = "﻿";

    static final String NEWLINE = "\n";

    static final String[] HEADERS = {
            "序号",
            "层级",
            "受影响口径编码",
            "受影响口径名称",
            "上游口径编码",
            "边类型",
            "来源说明",
            "规则指纹",
            "是否环内",
            "环内口径清单",
            "阻断结论"
    };

    private ImpactListExporter() {
    }

    /** 渲染成 CSV 全文（含 BOM 与表头）。 */
    public static String toCsv(ImpactList list) {
        StringBuilder sb = new StringBuilder(UTF8_BOM);
        sb.append(String.join(",", HEADERS)).append(NEWLINE);

        int seq = 1;
        for (ImpactEntry e : list.entries()) {
            String[] fields = row(e, seq++);
            for (int i = 0; i < fields.length; i++) {
                fields[i] = escape(fields[i]);
            }
            sb.append(String.join(",", fields)).append(NEWLINE);
        }
        return sb.toString();
    }

    /**
     * 建议导出文件名：带上被改动口径的编码，一眼认出这是哪次评审的影响清单。
     * 文件名只取编码里的字母数字与横线，避免路径分隔符与空格进文件名。
     */
    public static String suggestFileName(ImpactList list) {
        String raw = list.caliberCode() == null ? "" : list.caliberCode();
        String safe = raw.replaceAll("[^0-9A-Za-z_-]", "-");
        if (safe.isBlank()) {
            safe = "caliber";
        }
        return "变更影响清单-" + safe + ".csv";
    }

    /** 数据行数（不含 BOM 与表头行），用于核对导出文件与清单条目数是否一致。 */
    public static int dataRowCount(ImpactList list) {
        return list.size();
    }

    private static String[] row(ImpactEntry e, int seq) {
        return new String[]{
                String.valueOf(seq),
                e.levelLabel(),
                e.caliberCode(),
                e.caliberName(),
                e.upstreamCode(),
                e.edgeType().zh(),
                e.sourceNote(),
                e.ruleFingerprint(),
                e.inCycle() ? "是" : "否",
                e.cycleText(),
                e.blockConclusion()
        };
    }

    /** RFC4180 式引号转义：含逗号、引号或换行的字段用双引号包起来，内部引号翻倍。 */
    static String escape(String raw) {
        if (raw == null) {
            return "";
        }
        boolean needQuote = raw.indexOf(',') >= 0
                || raw.indexOf('"') >= 0
                || raw.indexOf('\n') >= 0
                || raw.indexOf('\r') >= 0;
        if (!needQuote) {
            return raw;
        }
        return '"' + raw.replace("\"", "\"\"") + '"';
    }
}