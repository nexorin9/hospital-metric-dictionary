package com.hospital.metricdict.caliber;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 口径样例生成器：确定性产出，不含随机数、不含真实院内数据。
 *
 * <p>仅用于测试数据层与本地跑批演示。生成的是「类目化」口径条目
 * （如 OUTPATIENT-00 住院口径），不是任何真实统计值，也不是最终对接面。
 *
 * <p>布局为「业务域 × 版本 × 域内序号」：同一 (业务域, 版本) 内序号逐级递增，
 * 序号 k 的 parent 恒为同域序号 k-1，故样例集天然是一条可上溯的层级链；
 * 跨版本则由 prev_version 串成版本链。
 */
public final class CaliberSampleGenerator {

    /** 口径业务域前缀：部门级统计口径按业务域成组。 */
    private static final String[] DOMAINS = {
            "OUTPATIENT", "INPATIENT", "SURGERY", "MEDICAL_TECH", "NURSING", "EMERGENCY",
            "MEDICARE", "QUALITY", "COST", "BED", "EQUIPMENT", "REVENUE"
    };

    /** 同域内序号上限：一条链 25 级，够验证层级上溯又不至于把测试拖慢。 */
    private static final int IDS_PER_CHAIN = 25;

    /** 口径末级科目词表：拼出院内读得懂的口径名称。 */
    private static final String[] SUBJECTS = {
            "例数", "人数", "占比", "均次费用", "床日均", "及时率",
            "并发症发生率", "药品占比", "排班人日", "在院人数"
    };

    /** 状态轮转：让样例集同时覆盖在途、已发布与已废止三种情形。 */
    private static final CaliberStatus[] STATUS_CYCLE = {
            CaliberStatus.PUBLISHED, CaliberStatus.PUBLISHED, CaliberStatus.PENDING_CONFIRM,
            CaliberStatus.PROPOSED, CaliberStatus.RETIRED
    };

    private static final LocalDate EPOCH = LocalDate.of(2021, 1, 1);
    private static final Instant BASE_UPDATED_AT = Instant.parse("2024-01-08T02:00:00Z");

    private CaliberSampleGenerator() {
    }

    /**
     * 生成 {@code count} 条样例口径。同一 {@code count} 必得同一结果，
     * 便于索引查询做可复现的命中断言。
     */
    public static List<Caliber> generate(int count) {
        List<Caliber> out = new ArrayList<>(Math.max(count, 0));
        int version = 1;
        outer:
        while (out.size() < count) {
            for (String domain : DOMAINS) {
                for (int idx = 0; idx < IDS_PER_CHAIN && out.size() < count; idx++) {
                    out.add(one(domain, idx, version, out.size()));
                }
                if (out.size() >= count) {
                    break outer;
                }
            }
            version++;
        }
        return out;
    }

    private static Caliber one(String domain, int idx, int version, int seq) {
        String subject = SUBJECTS[idx % SUBJECTS.length];
        String code = String.format("%s-%02d", domain, idx);
        CaliberStatus status = STATUS_CYCLE[idx % STATUS_CYCLE.length];
        LocalDate from = EPOCH.plusDays((long) (version * 365 + idx));

        List<String> downstream = new ArrayList<>();
        if (idx % 3 == 0) {
            downstream.add(String.format("DWN-%02d", idx));
            downstream.add(String.format("DWN-%02d", (idx + 7) % IDS_PER_CHAIN));
        }

        return Caliber.builder()
                .caliberCode(code)
                .version(version)
                .caliberName(domain + "-" + subject + "（第" + version + "版）")
                // 同域序号 k-1 已在本次生成中先行落库，父级必定存在
                .parentCode(idx == 0 ? null : String.format("%s-%02d", domain, idx - 1))
                .caliberText("口径原文（样例）：" + domain + " 域内 " + subject
                        + " 的统计口径定义，第 " + version + " 版；按就诊人次归集，不含退号记录。")
                .effectiveFrom(from)
                .effectiveTo(status.isArchived() ? from.plusDays(30) : null)
                .prevVersion(version == 1 ? null : version - 1)
                .status(status)
                .declaredDownstream(downstream)
                .updatedAt(BASE_UPDATED_AT.plusSeconds(seq))
                .build();
    }
}