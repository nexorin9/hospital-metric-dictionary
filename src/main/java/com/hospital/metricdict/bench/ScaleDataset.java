package com.hospital.metricdict.bench;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.graph.DependencyEdge;
import com.hospital.metricdict.rule.DerivedEdgeSet;
import com.hospital.metricdict.rule.RuleFingerprint;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 规模基准用的脱敏口径数据集生成器。
 *
 * <p>同一 {@code (size, seed)} 必得同一份数据集：层级、版本与依赖边都由自带的
 * 线性同余发生器推出，不读时钟、不读系统随机源，因此基准报告里的数字可以被人
 * 复算出来，索引命中断言也不会因为「这次随机、下次不随机」而翻车。
 *
 * <p>生成的是<b>类目级</b>口径条目（编码形如 {@code MEDICARE-00412}），不是任何
 * 真实院内口径，也不是最终对接面。依赖边一律由序号小的指向序号大的，因此图必
 * 无环——基准要量的是展开与影响分析的时延，不该被环检测的短路掩盖。
 */
public final class ScaleDataset {

    /** 容量基准的默认规模：一个三甲医院统计口径字典的量级。 */
    public static final int DEFAULT_SIZE = 10_000;

    /** 业务域前缀：与院内统计口径按域成组的习惯一致。 */
    private static final String[] DOMAINS = {
            "OUTPATIENT", "INPATIENT", "SURGERY", "MEDICAL_TECH", "NURSING", "EMERGENCY",
            "MEDICARE", "QUALITY", "COST", "BED", "EQUIPMENT", "REVENUE", "PHARMACY", "BLOOD"
    };

    /** 末级科目词表：拼出统计员读得懂的口径名称。 */
    private static final String[] SUBJECTS = {
            "例数", "人数", "占比", "均次费用", "床日均", "及时率",
            "并发症发生率", "药品占比", "排班人日", "在院人数", "出院率", "床位使用率"
    };

    /** 口径说明的开头，便于一眼认出是脱敏件。 */
    private static final String[] TEXT_PREFIX = {
            "按院内登记的统计口径归集", "以出院诊断为准，不含转科期间重复计数",
            "按手术编码主码归类", "按检验项目大类汇总"
    };

    private static final CaliberStatus[] STATUS_CYCLE = {
            CaliberStatus.PUBLISHED, CaliberStatus.PUBLISHED, CaliberStatus.PUBLISHED,
            CaliberStatus.PENDING_CONFIRM, CaliberStatus.PROPOSED, CaliberStatus.RETIRED
    };

    /** 每条链的层级深度：够长到能压出层级回溯的成本，又不至于让一次上溯上千行。 */
    private static final int CHAIN_DEPTH = 40;

    /** 每多少条编码补一个历史版本：让 (caliber_code, version) 的版本链查询也有量。 */
    private static final int VERSION_STRIDE = 7;

    private static final LocalDate EPOCH = LocalDate.of(2019, 1, 1);
    private static final Instant BASE_UPDATED_AT = Instant.parse("2024-01-08T02:00:00Z");

    private ScaleDataset() {
    }

    /**
     * 一份可复现的数据集：口径条目 + 派生规则边 + 可比对的内容指纹。
     *
     * @param calibers    口径条目（含层级与版本）
     * @param derivedSets 派生规则产出的依赖边，供影响分析按「派生」一类出清单
     * @param digest      覆盖编码、版本、层级与全部依赖边的 SHA-1 前 20 位
     */
    public record Dataset(List<Caliber> calibers, List<DerivedEdgeSet> derivedSets,
                          int chainCount, int declaredEdgeCount, int derivedEdgeCount,
                          String digest) {

        public Dataset {
            calibers = List.copyOf(calibers);
            derivedSets = List.copyOf(derivedSets);
        }

        public int size() {
            return calibers.size();
        }

        /** 全图边数：登记声明边 + 派生规则边。 */
        public int totalEdgeCount() {
            return declaredEdgeCount + derivedEdgeCount;
        }
    }

    /** 按默认规模与默认种子生成。 */
    public static Dataset generateDefault() {
        return generate(DEFAULT_SIZE, 20240108L);
    }

    /**
     * 生成<b>恰好</b> {@code size} 条口径的脱敏数据集。
     *
     * <p>「恰好」是硬约定：容量结论写的是「1 万条口径量级」，那库里就该正好 1 万条。
     * 每 {@value #VERSION_STRIDE} 条编码还要补一个历史版本，直接按 {@code size} 条编码生成
     * 会溢出，所以先反解出该发多少条编码，才能把总数压回 {@code size}。
     *
     * @param size 口径条目总数（含历史版本行）
     * @param seed 随机种子；同一 seed 必得同一份数据集
     */
    public static Dataset generate(int size, long seed) {
        if (size <= 0) {
            throw new IllegalArgumentException("基准数据集至少要 1 条口径，收到 " + size);
        }
        int codes = codeCountFor(size);
        Lcg rng = new Lcg(seed);
        List<Caliber> out = new ArrayList<>(size);
        int chainCount = (codes + CHAIN_DEPTH - 1) / CHAIN_DEPTH;
        int declaredEdges = 0;

        for (int seq = 0; seq < codes; seq++) {
            int chain = seq / CHAIN_DEPTH;
            int depth = seq % CHAIN_DEPTH;
            String domain = DOMAINS[chain % DOMAINS.length];
            String code = String.format("%s-%05d", domain, seq);
            String parent = depth == 0 ? null : code(seq - 1);

            // 登记声明的下游：同链后继（跳 1 与跳 3），外加一条跨链边。
            // 一律指向序号更大的编码，图因此天然无环。
            List<String> downstream = new ArrayList<>(3);
            if (seq + 1 < codes && (seq % CHAIN_DEPTH) < CHAIN_DEPTH - 1) {
                downstream.add(code(seq + 1));
                declaredEdges++;
            }
            if (seq + 3 < codes && (seq + 3) / CHAIN_DEPTH == chain) {
                downstream.add(code(seq + 3));
                declaredEdges++;
            }
            if (depth == CHAIN_DEPTH - 1 && seq + CHAIN_DEPTH < codes) {
                downstream.add(code(seq + CHAIN_DEPTH));
                declaredEdges++;
            }

            out.add(Caliber.builder()
                    .caliberCode(code)
                    .version(1)
                    .caliberName(String.format("%s·%s（%s层）", domain, SUBJECTS[depth % SUBJECTS.length], depth))
                    .parentCode(parent)
                    .caliberText("%s：口径 %s，统计范围含退院与在院两类，仅用于规模基准，不代表真实业务数据。"
                            .formatted(TEXT_PREFIX[rng.nextInt(TEXT_PREFIX.length)], code))
                    .effectiveFrom(EPOCH.plusDays(seq % 1500L))
                    .updatedAt(BASE_UPDATED_AT.plusSeconds(3600L * (seq % 8760)))
                    .status(STATUS_CYCLE[depth % STATUS_CYCLE.length])
                    .declaredDownstream(downstream)
                    .build());

            // 每 VERSION_STRIDE 条编码补一个已废止的上一版本：
            // 版本链、归档查询与主键 (caliber_code, version) 的命中验证都靠它。
            if (seq % VERSION_STRIDE == 0) {
                out.add(Caliber.builder()
                        .caliberCode(code)
                        .version(2)
                        .caliberName(String.format("%s·%s（第 2 版）", domain, SUBJECTS[depth % SUBJECTS.length]))
                        .parentCode(parent)
                        .caliberText("%s：口径 %s 第 2 版，历史版本，已废止，仅用于规模基准。"
                                .formatted(TEXT_PREFIX[rng.nextInt(TEXT_PREFIX.length)], code))
                        .effectiveFrom(EPOCH.plusDays(1500 + seq % 400L))
                        .updatedAt(BASE_UPDATED_AT.plusSeconds(3600L * (seq % 8760) + 1800L))
                        .status(CaliberStatus.RETIRED)
                        .prevVersion(1)
                        .declaredDownstream(List.of())
                        .build());
            }
        }

        List<DerivedEdgeSet> derivedSets = derived(out, codes);
        int derivedEdges = derivedSets.stream().mapToInt(DerivedEdgeSet::size).sum();
        return new Dataset(out, derivedSets, chainCount, declaredEdges, derivedEdges,
                digestOf(out, derivedSets));
    }

    /**
     * 反解「该发多少条编码」，使最终条目数正好落在 {@code size}。
     *
     * <p>每 {@value #VERSION_STRIDE} 条编码额外补一个历史版本，于是
     * {@code 总数 = 编码数 + ceil(编码数 / 7)}。这个方程用一次不动点迭代就能解：
     * 先假设「一条编码都不额外补」，每轮把多出来的那部分从编码数里扣回去，
     * 直到不再变化（实测三轮内收敛）。
     */
    static int codeCountFor(int size) {
        int codes = size;
        while (true) {
            int extras = (codes + VERSION_STRIDE - 1) / VERSION_STRIDE;
            int next = size - extras;
            if (next == codes) {
                return codes;
            }
            codes = next;
        }
    }

    /**
     * 派生规则边：模拟院内派生规则（如「分子取自某口径」这类脚本关系）跑出来的依赖，
     * 走的是和登记声明边不同的来源，影响分析里要单独一栏。
     *
     * @param codes 编码总数；序号越界的目标直接跳过，不去猜「多出来的那几个版本行」
     */
    private static List<DerivedEdgeSet> derived(List<Caliber> calibers, int codes) {
        String source = "scale_bench_derived.sql";
        String fp = RuleFingerprint.sha1(source);
        List<DependencyEdge> edges = new ArrayList<>(codes / 20 + 1);
        for (int seq = 0; seq + 5 < codes; seq += 19) {
            String from = code(seq);
            String to = code(seq + 5);
            if (calibers.stream().noneMatch(c -> c.caliberCode().equals(from) && c.version() == 1)) {
                continue;
            }
            if (calibers.stream().noneMatch(c -> c.caliberCode().equals(to) && c.version() == 1)) {
                continue;
            }
            edges.add(DependencyEdge.derived(from, to, fp));
        }
        return List.of(new DerivedEdgeSet(source, fp, edges));
    }

    private static String code(int seq) {
        int chain = seq / CHAIN_DEPTH;
        return String.format("%s-%05d", DOMAINS[chain % DOMAINS.length], seq);
    }

    /**
     * 数据集内容指纹：同一 (size, seed) 必得同一串，改一个字节就会变。
     *
     * <p>口径说明文本必须一并算进指纹：它是唯一随种子变化的字段，不算的话换种子
     * 会得到同一串摘要，「换种子指纹即变」这句话就成了空话，报告里的可复现性结论
     * 也就跟着立不住。
     */
    private static String digestOf(List<Caliber> calibers, List<DerivedEdgeSet> derivedSets) {
        StringBuilder sb = new StringBuilder();
        calibers.forEach(c -> sb.append(c.caliberCode()).append('@').append(c.version())
                .append('#').append(c.parentCode() == null ? "-" : c.parentCode())
                .append('/').append(c.status().name())
                .append('|').append(c.caliberText())
                .append(';').append(String.join(",", c.declaredDownstream())).append('\n'));
        derivedSets.forEach(set -> set.edges().forEach(e -> sb.append(e.from()).append("->")
                .append(e.to()).append(':').append(e.type().wire()).append('\n')));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(md.digest(sb.toString().getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 20);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("本机 JDK 缺 SHA-1，基准数据集无法生成指纹", e);
        }
    }

    /**
     * 自带的线性同余发生器。不用 {@code java.util.Random}：基准要的是「换台机器、
     * 换个 JDK 也是同一份数据」，发生器的算法自己写死最稳。
     */
    private static final class Lcg {
        private static final long MULTIPLIER = 6364136223846793005L;
        private static final long INCREMENT = 1442695040888963407L;
        private long state;

        private Lcg(long seed) {
            this.state = seed;
        }

        private int nextInt(int bound) {
            state = state * MULTIPLIER + INCREMENT;
            return (int) Math.floorMod(state >>> 17, (long) bound);
        }
    }
}