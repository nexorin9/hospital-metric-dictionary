package com.hospital.metricdict.mapping;

import java.util.HashSet;
import java.util.Set;

/**
 * 列名与口径名的字面重合度。这是<b>模式路径的唯一闸门</b>：
 * 单位一致、时间窗一致、字符类型一致这三项，对「数量」类字段来说同时成立的组合非常多，
 * 没有字面重合度兜底，{@code 血红蛋白含量(g/l)} 会挂到任何一条以 g/l 计量的口径上。
 *
 * <p>算法刻意做得很笨：去重后的汉字/字母集合求交集，除以较短一侧的集合大小。
 * 不做编辑距离、不做分词、不做同义词扩展——一旦引入相似度算法，
 * 「挂不上」这件事就会变成「总能挂上一点」，而挂错口径比挂不上危险得多。
 *
 * <p>高频虚词（量、数、值、金额、比例……）在两边都剔除：这些字几乎出现在每个指标名里，
 * 留着等于白送重合度。
 */
public final class LexicalOverlap {

    private LexicalOverlap() {
    }

    /** 高频虚词，两侧同时剔除。 */
    private static final String STOP_CHARS = "量的数值金额比例及与和共计该项次条份之其为以对于被";

    /** 闸门：重合度低于此值一律不产出模式候选。 */
    public static final double GATE = 0.34;

    /** 归一化键之间的重合度，取值 [0,1]。 */
    public static double of(String keyA, String keyB) {
        Set<Character> a = chars(keyA);
        Set<Character> b = chars(keyB);
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        int shared = 0;
        for (char c : a) {
            if (b.contains(c)) {
                shared++;
            }
        }
        return (double) shared / Math.min(a.size(), b.size());
    }

    public static boolean passesGate(String keyA, String keyB) {
        return of(keyA, keyB) >= GATE;
    }

    private static Set<Character> chars(String key) {
        Set<Character> out = new HashSet<>();
        if (key == null) {
            return out;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (STOP_CHARS.indexOf(c) >= 0) {
                continue;
            }
            out.add(c);
        }
        return out;
    }
}
