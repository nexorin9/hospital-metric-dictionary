package com.hospital.metricdict.policy;

import com.hospital.metricdict.mapping.MatchPath;

/**
 * 置信度分箱：[lower, upper) 半开区间，最后一箱在 1.0 处闭口（1.00 是合法置信度，不能漏）。
 *
 * <p>只保留有列的箱。空箱是排版噪声，不是信息——界面表格里少一行 0 不影响判断。
 */
public record ConfidenceBin(
        MatchPath path,
        double lower,
        double upper,
        int count,
        java.util.List<String> sampleTriples) {

    public ConfidenceBin {
        sampleTriples = sampleTriples == null ? java.util.List.of() : java.util.List.copyOf(sampleTriples);
        if (path == null) {
            throw new IllegalArgumentException("分箱必须带路径标识，无命中列请用 ConfidenceBin.unmatchedBox()");
        }
    }

    public static boolean inBin(double confidence, double lower, double upper) {
        if (confidence < lower) {
            return false;
        }
        // 1.0 归入最后一箱
        return confidence < upper || (upper >= 1.0 && confidence <= 1.0);
    }

    public boolean contains(double confidence) {
        return inBin(confidence, lower, upper);
    }

    /** 该箱是否被给定阈值劈开——阈值落在此箱内，说明调它会改变部分列的分流结果。 */
    public boolean straddles(double threshold) {
        return threshold > lower && threshold < upper;
    }

    /** 该箱整体位于阈值之上。 */
    public boolean entirelyAtOrAbove(double threshold) {
        return lower >= threshold;
    }

    public String label() {
        return "[" + fmt(lower) + ", " + fmt(upper) + (upper >= 1.0 ? "]" : ")");
    }

    /** 箱标题：路径名 + 区间，例如「模式 [0.55, 0.70)」。 */
    public String title() {
        return path.zh() + " " + label();
    }

    private static String fmt(double v) {
        return String.format("%.2f", v);
    }
}
