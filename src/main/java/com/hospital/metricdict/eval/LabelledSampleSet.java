package com.hospital.metricdict.eval;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.mapping.AliasTable;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.SampleNormalizer;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 脱敏标注样例集：模型路径与确定性路径跑的是<b>同一份</b>输入。
 *
 * <p>构造原则：
 * <ol>
 *   <li><b>同一列两个路径各跑一遍</b>——对照评测的前提是输入完全一致，
 *       否则两列耗时/命中率没有可比性。</li>
 *   <li><b>负例必须够量</b>——负例是 ETL 技术字段，本来就不该挂上任何口径；
 *       漏掉它们，评测就只剩「命中率」，看不见误挂。</li>
 *   <li><b>样例值只留形态</b>——写 {@code 1,234.56}、{@code 0.92}、{@code 结算完成} 这类形态值，
 *       不写任何具体住院号、处方号、姓名；连 {@link com.hospital.metricdict.mapping.DeidentificationGuard}
 *       那一关都过不去的样例，本来就不该出现在评测集里。</li>
 * </ol>
 *
 * <p>口径与列名均为虚构的院内口径样例（编码形如 {@code MT-…}），
 * 不对应任何一家医院的真实口径编号，仅用于让评测可复现。
 */
public final class LabelledSampleSet {

    /** 指标集名称，随口径规模变化后由 {@link #label()} 体现，报告里据此标注可复现性。 */
    private final String label;
    private final List<Caliber> calibers;
    private final AliasTable aliasTable;
    private final List<LabelledColumn> columns;

    private LabelledSampleSet(String label, List<Caliber> calibers, AliasTable aliasTable,
                              List<LabelledColumn> columns) {
        this.label = label;
        this.calibers = List.copyOf(calibers);
        this.aliasTable = aliasTable;
        this.columns = List.copyOf(columns);
    }

    // ---------------------------------------------------------------- 样例集装配

    /** 口径样例：编码、名称、口径原文、院内俗称、样例形态值。 */
    private record Spec(String code, String name, String text, String alias, String sample) {
    }

    private static final List<Spec> SPECS = List.of(
            new Spec("MT-IN-COST-002", "次均住院费用", "住院总费用除以出院人次，单位元",
                    "人均住院花销", "1,286.40"),
            new Spec("MT-OUT-REVENUE-004", "门诊收入", "门急诊收入合计，单位元",
                    "门诊总收入", "86,420.00"),
            new Spec("MT-IN-REVENUE-001", "住院收入", "住院业务收入合计，单位元",
                    "住院总收入", "512,300.00"),
            new Spec("MT-CASE-COUNT-011", "出院人次", "报告期内办理出院的患者人次",
                    "出院人数", "出院"),
            new Spec("MT-OUT-COUNT-012", "门急诊人次", "门诊与急诊接诊人次合计",
                    "门诊就诊量", "3,240"),
            new Spec("MT-BED-UTIL-020", "床位使用率", "实际占用床日与可用床日之比，单位百分数",
                    "病床使用率", "92.4%"),
            new Spec("MT-AVG-LOS-021", "平均住院日", "出院者平均住院天数，单位天",
                    "住院天数均值", "8.6"),
            new Spec("MT-OP-COUNT-030", "手术台次", "报告期内开展的手术台次",
                    "手术量", "台次"),
            new Spec("MT-EMER-COUNT-031", "急诊人次", "急诊科接诊人次",
                    "急诊接诊量", "人次"),
            new Spec("MT-LAB-COST-040", "检验费用", "检验类项目收费合计，单位元",
                    "化验费", "18,760.00"),
            new Spec("MT-DRUG-COST-041", "药品费用", "药品类收费合计，单位元",
                    "药费", "96,540.00"),
            new Spec("MT-CONSUM-COST-042", "耗材费用", "卫生材料类收费合计，单位元",
                    "材料费", "23,180.00"),
            new Spec("MT-CHECK-COUNT-050", "检查人次", "影像、超声等检查项目人次",
                    "检查量", "1,180"),
            new Spec("MT-BLOOD-COST-051", "输血费用", "输血类项目收费合计，单位元",
                    "血费", "4,320.00"),
            new Spec("MT-PHARM-RATIO-060", "药品收入占比", "药品费用占医疗收入的比重，单位百分数",
                    "药占比", "38.1%"),
            new Spec("MT-CONSUM-RATIO-061", "耗材收入占比", "耗材费用占医疗收入的比重，单位百分数",
                    "耗材占比", "9.2%"),
            new Spec("MT-ICU-COUNT-070", "重症监护人次", "重症监护病房收治人次",
                    "重症人次", "86"),
            new Spec("MT-EMR-QUAL-080", "病案首页完整率", "病案首页必填项完整占比，单位百分数",
                    "病案完整率", "97.5%"),
            new Spec("MT-SURG-QUAL-081", "手术切口感染率", "手术部位感染例数占比，单位百分数",
                    "切口感染率", "0.6%"),
            new Spec("MT-APPROVAL-090", "审批通过笔数", "流程引擎中审批通过的笔数",
                    "审批通过量", "笔"),
            new Spec("MT-CLAIM-COUNT-100", "医保结算笔数", "医保窗口完成结算的笔数",
                    "医保结算量", "12,480"),
            new Spec("MT-CLAIM-AMOUNT-101", "医保结算金额", "医保基金支付金额合计，单位元",
                    "医保支付额", "3,860,000.00"),
            new Spec("MT-SELF-AMOUNT-102", "个人自付金额", "患者个人承担的金额合计，单位元",
                    "自付金额", "612,300.00"),
            new Spec("MT-DRG-POINTS-110", "DRG分组点数", "按 DRG 分组规则计算的点数",
                    "分组点数", "1,842"));

    /** 负例：报表里的技术字段，与任何统计口径都无关，不该被挂上去。 */
    private static final String[] NEGATIVES = {
            "etl_batch_no", "etl_run_id", "sys_create_time", "sys_update_time",
            "row_hash", "dw_partition_key", "dw_layer_code", "src_system_code",
            "calc_trace_id", "job_instance_no", "data_line_no", "checksum_value",
            "dw_sync_flag", "etl_warn_flag", "src_table_name", "commit_lsn"};

    /** 样例列分布的视图，避免所有列挤在一个视图里掩盖视图名对匹配的影响。 */
    private static final String[] VIEWS = {
            "v_fee_detail", "v_outpatient_stat", "v_ward_daily"};

    /** 负例单独放一个视图：技术字段本来就来自跑批层，不混在业务视图里。 */
    private static final String NEGATIVE_VIEW = "v_etl_audit";

    /** 批号占位：样例集里不出现任何形似真实批号的取值。 */
    private static final String BATCH = "<示例批次·评测>";

    /**
     * 标准脱敏标注样例集：24 条口径 × 4 种列名变体 + 16 列负例 = 112 列。
     */
    public static LabelledSampleSet standard() {
        List<Caliber> calibers = new ArrayList<>();
        AliasTable alias = new AliasTable();
        List<LabelledColumn> columns = new ArrayList<>();
        Map<String, Integer> ordinalOfView = new LinkedHashMap<>();
        Instant registered = Instant.parse("2026-01-05T00:00:00Z");

        for (int i = 0; i < SPECS.size(); i++) {
            Spec s = SPECS.get(i);
            calibers.add(Caliber.builder()
                    .caliberCode(s.code())
                    .version(1)
                    .caliberName(s.name())
                    .caliberText(s.text())
                    .effectiveFrom(LocalDate.of(2025, 1, 1))
                    .status(CaliberStatus.PUBLISHED)
                    .declaredDownstream(List.of("报表中心", "医保结算对账"))
                    .updatedAt(registered)
                    .build());
            alias.put(s.alias(), s.code());

            String view = VIEWS[i % VIEWS.length];
            // 四种列名变体：精确同名、院内俗称、带期次前缀、带统计口径后缀。
            // 覆盖的是报表导出时最常见的几种「同一个口径、四种叫法」。
            columns.add(labelled(view, next(ordinalOfView, view), s.name(), s.code(), s.sample(), "精确同名", registered));
            columns.add(labelled(view, next(ordinalOfView, view), s.alias(), s.code(), s.sample(), "院内俗称", registered));
            columns.add(labelled(view, next(ordinalOfView, view), "本期_" + s.name(), s.code(), s.sample(), "带期次前缀", registered));
            columns.add(labelled(view, next(ordinalOfView, view), s.name() + "(本月)", s.code(), s.sample(), "带口径后缀", registered));
        }

        int negOrdinal = 0;
        for (String name : NEGATIVES) {
            negOrdinal++;
            columns.add(labelled(NEGATIVE_VIEW, negOrdinal, name, "", "—", "技术字段负例", registered));
        }

        return new LabelledSampleSet(
                "标准脱敏标注集（口径 %d 条 · 列 %d 条）".formatted(SPECS.size(), columns.size()),
                calibers, alias, columns);
    }

    private static LabelledColumn labelled(String view, int ordinal, String colName,
                                           String gold, String sample, String variant, Instant registered) {
        List<String> samples = List.of(sample, sample + "（样例）");
        ExportColumn col = new ExportColumn(view, ordinal, colName, samples,
                SampleNormalizer.fingerprint(samples), BATCH, registered);
        return new LabelledColumn(col, gold, variant);
    }

    private static int next(Map<String, Integer> ordinalOfView, String view) {
        return ordinalOfView.merge(view, 1, Integer::sum);
    }

    // ---------------------------------------------------------------- 只读访问

    public String label() {
        return label;
    }

    public List<Caliber> calibers() {
        return calibers;
    }

    public AliasTable aliasTable() {
        return aliasTable;
    }

    public List<LabelledColumn> columns() {
        return columns;
    }

    public int size() {
        return columns.size();
    }

    public long positiveCount() {
        return columns.stream().filter(c -> !c.expectsUnmapped()).count();
    }

    public long negativeCount() {
        return columns.stream().filter(LabelledColumn::expectsUnmapped).count();
    }

    /** 样例集涉及的视图名，保持首次出现顺序。 */
    public List<String> viewNames() {
        Set<String> names = new LinkedHashSet<>();
        columns.forEach(c -> names.add(c.column().viewName()));
        return List.copyOf(names);
    }

    /** 某个视图下的全部样例列，供 {@link com.hospital.metricdict.mapping.DeterministicMatcher#matchView} 逐视图跑。 */
    public List<LabelledColumn> columnsOfView(String viewName) {
        List<LabelledColumn> out = new ArrayList<>();
        for (LabelledColumn c : columns) {
            if (c.column().viewName().equals(viewName)) {
                out.add(c);
            }
        }
        return out;
    }

    /**
     * 空样例集。只用于校验「空输入直接拒绝」这条边界——
     * 空集若被容忍，跑出来的会是命中率 0% 的空报告，看着像结论，其实是根本没跑。
     */
    public static LabelledSampleSet empty() {
        return new LabelledSampleSet("空样例集", List.of(), new AliasTable(), List.of());
    }

    /**
     * 追加一列，返回新样例集。
     *
     * <p>用于把「样例值未脱敏」这类本该被安全拒收的列<b>真的塞进评测集里</b>：
     * 只有让脱敏守卫撞上真输入，才能验证它上抛而不是被算成一列未命中。
     */
    public LabelledSampleSet withExtra(LabelledColumn extra) {
        if (extra == null) {
            throw new IllegalArgumentException("追加的样例列为空");
        }
        List<LabelledColumn> merged = new ArrayList<>(columns);
        merged.add(extra);
        return new LabelledSampleSet(label, calibers, aliasTable, merged);
    }
}