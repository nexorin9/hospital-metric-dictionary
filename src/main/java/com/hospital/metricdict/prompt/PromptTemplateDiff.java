package com.hospital.metricdict.prompt;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.ArrayList;
import java.util.List;

/**
 * 两版提示模板的差异视图。
 *
 * <p>这个视图存在的理由很具体：某天一批列的映射结果整体变了，排查方向有两个——
 * <b>提示改了</b>，还是<b>字典口径改了</b>。两个原因的处理完全不同（前者去问写提示的人，
 * 后者去问口径归口的人），所以差异必须是<b>可查的片段</b>，不能只丢一句
 * 「指纹不同」。指纹只能告诉你变了，diff 才能告诉你变成了什么。
 *
 * <p>算法取 LCS（最长公共子序列）逐行对齐，规模就是几十行提示，
 * 不需要引入任何依赖；输出按行给出 {@code 同 / 增 / 删 / 改} 四类，
 * 增删对相邻时合成「改」，复核面板上不用对着两段看。
 */
public record PromptTemplateDiff(
        String templateId,
        int fromVersion,
        int toVersion,
        String fromFingerprint,
        String toFingerprint,
        List<DiffLine> lines) {

    /** 提示模板 diff 的行类别。 */
    public enum LineKind {
        SAME("同"), ADDED("增"), REMOVED("删"), CHANGED("改");

        private final String zh;

        LineKind(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    /** 差异行。{@code leftLine}/{@code rightLine} 为 null 表示该侧不存在此行。 */
    public record DiffLine(LineKind kind, Integer leftLine, Integer rightLine, String text) {

        public String render() {
            return "%s L%-3s→L%-3s %s".formatted(kind.zh(),
                    leftLine == null ? "-" : String.valueOf(leftLine),
                    rightLine == null ? "-" : String.valueOf(rightLine),
                    text);
        }
    }

    public PromptTemplateDiff {
        lines = lines == null ? List.of() : List.copyOf(lines);
        PromptTemplate.requireSha1(fromFingerprint, "旧版提示模板指纹");
        PromptTemplate.requireSha1(toFingerprint, "新版提示模板指纹");
    }

    /** 两个版本的指纹是否相同。相同即正文逐字相同，diff 视图此时必然全行「同」。 */
    public boolean identical() {
        return fromFingerprint.equals(toFingerprint);
    }

    public boolean changed() {
        return !identical();
    }

    public List<DiffLine> changedLines() {
        return lines.stream().filter(l -> l.kind() != LineKind.SAME).toList();
    }

    public long changedLineCount() {
        return changedLines().size();
    }

    /** 面板上一段可直接读的差异文本。 */
    public String render() {
        StringBuilder sb = new StringBuilder();
        sb.append("%s v%d(%s) → v%d(%s)".formatted(templateId, fromVersion,
                fromFingerprint.substring(0, 8), toVersion, toFingerprint.substring(0, 8)));
        if (identical()) {
            sb.append("：两版正文逐字相同");
            return sb.toString();
        }
        sb.append("：共 %d 行改动".formatted(changedLineCount()));
        for (DiffLine l : lines) {
            sb.append('\n').append(l.render());
        }
        return sb.toString();
    }

    /** 对两个版本做逐行 diff。任一版本不存在时直接拒收，不做「拿空版本当新模板」的猜测。 */
    public static PromptTemplateDiff of(PromptTemplate from, PromptTemplate to) {
        if (from == null || to == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "提示模板 diff 缺少参与比较的版本，拒绝以空模板充当某一侧");
        }
        if (!from.templateId().equals(to.templateId())) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示模板 diff 的两侧不是同一模板（'%s' vs '%s'），跨模板比较无意义",
                    from.templateId(), to.templateId());
        }
        List<String> a = from.body().lines().toList();
        List<String> b = to.body().lines().toList();
        return new PromptTemplateDiff(from.templateId(), from.version(), to.version(),
                from.fingerprint(), to.fingerprint(), align(a, b));
    }

    /** LCS 对齐后产出差异行；相邻的「删+增」合成「改」。 */
    private static List<DiffLine> align(List<String> a, List<String> b) {
        int n = a.size();
        int m = b.size();
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i][j] = a.get(i).equals(b.get(j))
                        ? lcs[i + 1][j + 1] + 1
                        : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        List<DiffLine> raw = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (a.get(i).equals(b.get(j))) {
                raw.add(new DiffLine(LineKind.SAME, i + 1, j + 1, a.get(i)));
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                raw.add(new DiffLine(LineKind.REMOVED, i + 1, null, a.get(i)));
                i++;
            } else {
                raw.add(new DiffLine(LineKind.ADDED, null, j + 1, b.get(j)));
                j++;
            }
        }
        while (i < n) {
            raw.add(new DiffLine(LineKind.REMOVED, i + 1, null, a.get(i)));
            i++;
        }
        while (j < m) {
            raw.add(new DiffLine(LineKind.ADDED, null, j + 1, b.get(j)));
            j++;
        }
        return mergeChanged(raw);
    }

    /** 相邻的「删」+「增」合成一「改」行；其余行原样保留。 */
    private static List<DiffLine> mergeChanged(List<DiffLine> raw) {
        List<DiffLine> out = new ArrayList<>(raw.size());
        for (int k = 0; k < raw.size(); k++) {
            DiffLine cur = raw.get(k);
            DiffLine nxt = k + 1 < raw.size() ? raw.get(k + 1) : null;
            if (cur.kind() == LineKind.REMOVED && nxt != null && nxt.kind() == LineKind.ADDED) {
                out.add(new DiffLine(LineKind.CHANGED, cur.leftLine(), nxt.rightLine(),
                        "旧：" + cur.text() + " ／ 新：" + nxt.text()));
                k++;
                continue;
            }
            out.add(cur);
        }
        return out;
    }
}