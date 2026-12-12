package com.hospital.metricdict.mapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 列名归一化。确定性挂载路径的第 0 步，也是整条路径可复算的前提：
 * 同一个字段在院内不同系统里写法差异极大（{@code 血红蛋白含量(HB)} /
 * {@code 血红蛋白含量_hb} / {@code Ｈｂ 血红蛋白含量}），不归一化就没有「精确匹配」可言。
 *
 * <p>两种形态：
 * <ul>
 *   <li>{@link #display(String)} —— 把全半角、分隔符、括号统一掉，得到
 *       「金额 元」「血红蛋白 含量 hb」这样的分词形态，供<b>单位/时间窗/字符类型</b>抽取用；
 *       括号与百分号必须在这里保留下来，否则 {@code (％)} 这个单位线索会被当成噪声抹掉。</li>
 *   <li>{@link #key(String)} —— 在 display 基础上再去掉所有分隔符与标点，
 *       得到「金额元」「血红蛋白含量hb」，供<b>精确匹配与别名匹配</b>做等值比较。</li>
 * </ul>
 *
 * <p>归一化只动写法，不动业务含义：不改同义词、不做繁简转换、不删业务后缀
 * （「金额」和「金额占比」归一化后仍是两个不同的 key，不能因为长得像就合并）。
 */
public final class ColumnNameNormalizer {

    private ColumnNameNormalizer() {
    }

    /** 视为分隔符的字符：空白、下划线、连字符、斜杠、括号、书名号、常见标点。 */
    private static final String SEPARATORS = " \t\r\n　_\\-/|,;:、，。.()（）[]【】{}《》<>\"'`’‘“”!?！？~@#$&*+=^";

    /**
     * 分词形态：全角转半角 → 转小写 → 每段连续分隔符折成单个空格 → 去首尾空白。
     * 分隔符本身被替换为空格而不是删除，保留词边界（{@code a_b} 与 {@code ab} 不等价）。
     */
    public static String display(String raw) {
        if (raw == null) {
            return "";
        }
        String half = SampleNormalizer.toHalfWidth(raw).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(half.length());
        boolean pendingSpace = false;
        for (int i = 0; i < half.length(); i++) {
            char ch = half.charAt(i);
            if (SEPARATORS.indexOf(ch) >= 0) {
                if (sb.length() > 0) {
                    pendingSpace = true;
                }
                continue;
            }
            if (pendingSpace) {
                sb.append(' ');
                pendingSpace = false;
            }
            sb.append(ch);
        }
        return sb.toString();
    }

    /** 匹配键：分词形态再去掉所有空格。等值比较只在键上做。 */
    public static String key(String raw) {
        String disp = display(raw);
        StringBuilder sb = new StringBuilder(disp.length());
        for (int i = 0; i < disp.length(); i++) {
            char ch = disp.charAt(i);
            if (!Character.isWhitespace(ch) && SEPARATORS.indexOf(ch) < 0) {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /** 分词形态切出的词元（已去空）。 */
    public static List<String> tokens(String raw) {
        String disp = display(raw);
        List<String> out = new ArrayList<>();
        for (String t : disp.split(" ")) {
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }
}
