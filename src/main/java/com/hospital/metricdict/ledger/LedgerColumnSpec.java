package com.hospital.metricdict.ledger;

import java.util.List;

/**
 * 口径对照表的<b>列规范</b>：一列导出件的表头，加上给业务人员看的<b>一句白话含义</b>。
 *
 * <p>为什么要把「含义」也做成数据而不是写在页面上：导出的 CSV 会脱离本系统流转，
 * 收到文件的人在 Excel 里看到的只有一串英文列名。把解释放进导出件与页面共用的这一份规范，
 * 页面上的字段说明、导出件旁的使用提示、以及将来新加列时的自检，都以它为准，
 * 不会出现「页面解释了、文件里没写」或者两处解释打架。
 *
 * <p>硬约束：<b>含义里不写内部方法名、内部类名与算法名</b>。这条列是给人看的，
 * 写 {@code MatchReport.matched} 对统计口径管理员毫无帮助；只写「这一列挂到了哪条口径」。
 */
public record LedgerColumnSpec(String header, String meaning) {

    public LedgerColumnSpec {
        if (header == null || header.isBlank()) {
            throw new IllegalArgumentException("列名不得为空");
        }
        if (meaning == null || meaning.isBlank()) {
            throw new IllegalArgumentException("列 '" + header + "' 缺一句白话含义");
        }
    }

    /**
     * 已挂载片（口径对照表本体）的列规范。顺序按院内对账时的读法排：
     * 先看口径是谁、怎么定义的、生效到什么时候，再看落到哪一列、多确信、谁确认的、现在什么状态。
     */
    public static final List<LedgerColumnSpec> MAPPED_COLUMNS = List.of(
            new LedgerColumnSpec("口径编码", "这条口径在字典里的唯一编号，也是对外写回主数据时用的编号"),
            new LedgerColumnSpec("口径名称", "院内给这条口径起的中文名"),
            new LedgerColumnSpec("口径原文摘要", "院内登记的口径定义原文的前若干字，用来判断这条口径讲的是不是这件事"),
            new LedgerColumnSpec("生效期间", "这条口径从哪天起算、到哪天为止；长期有效的写「至今」"),
            new LedgerColumnSpec("报表视图", "这列是从哪个报表导出视图里取到的"),
            new LedgerColumnSpec("列序号", "该列在这个视图里排第几，从 1 开始"),
            new LedgerColumnSpec("列名", "导出表里的列标题原文"),
            new LedgerColumnSpec("样例指纹", "这列样例值的指纹；对不上就说明样例形态变了，本行结论要重新确认"),
            new LedgerColumnSpec("置信度", "系统对这条挂载有多大把握，取值 0 到 1"),
            new LedgerColumnSpec("确认人", "院内哪位统计口径管理员在界面上确认过这一条；没人确认时留空"),
            new LedgerColumnSpec("确认时间", "确认这一刻的时间"),
            new LedgerColumnSpec("当前状态", "这条口径现在处在提案、待确认、已发布还是已废止")
    );

    /**
     * 未挂载片（挂不上的列清单）的列规范。
     *
     * <p>末列 {@code target_code} 恒为空，是刻意留的：收到文件的人一眼就能看出
     * 「这一行没有口径」，不会顺手把最近候选抄进下游表格。
     */
    public static final List<LedgerColumnSpec> UNMAPPED_COLUMNS = List.of(
            new LedgerColumnSpec("视图", "这列是从哪个报表导出视图里取到的"),
            new LedgerColumnSpec("列序号", "该列在这个视图里排第几，从 1 开始"),
            new LedgerColumnSpec("列名", "导出表里的列标题原文"),
            new LedgerColumnSpec("挂不上原因码", "系统给出的归类代码，便于按码统计是缺数据、是分数不够、是有并列、还是对端没返回"),
            new LedgerColumnSpec("挂不上原因", "这一列为什么没能挂上口径的人话说明：没候选、分数没过线、并列最高分、或对端未判定"),
            new LedgerColumnSpec("最近候选口径（仅参考）", "系统认为最接近哪条口径，以及有多接近；它不是挂载结果"),
            new LedgerColumnSpec("处置状态", "这一列接下来怎么办：还没处置、补了别名、新建了口径、还是认定本视图里无意义"),
            new LedgerColumnSpec("处置人", "登记处置的院内经办人"),
            new LedgerColumnSpec("处置时间", "登记处置的时间"),
            new LedgerColumnSpec("target_code", "恒为空：本行没有口径，任何下游都不得据此认定映射")
    );

    /** 已挂载片的表头数组，导出与页面共用，避免两处各写一遍导致错位。 */
    public static String[] mappedHeaders() {
        return MAPPED_COLUMNS.stream().map(LedgerColumnSpec::header).toArray(String[]::new);
    }

    /** 未挂载片的表头数组。 */
    public static String[] unmappedHeaders() {
        return UNMAPPED_COLUMNS.stream().map(LedgerColumnSpec::header).toArray(String[]::new);
    }
}