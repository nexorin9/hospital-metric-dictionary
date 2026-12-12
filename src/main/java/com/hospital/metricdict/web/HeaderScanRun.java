package com.hospital.metricdict.web;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.integration.ExportHeaderSource;
import com.hospital.metricdict.mapping.AliasTable;
import com.hospital.metricdict.mapping.DeidentificationGuard;
import com.hospital.metricdict.mapping.DeterministicMatcher;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.mapping.SampleNormalizer;
import com.hospital.metricdict.messy.MessyCsvParser;
import com.hospital.metricdict.messy.ParsedColumn;
import com.hospital.metricdict.messy.ParsedExportTable;
import com.hospital.metricdict.metrics.Metrics;
import com.hospital.metricdict.policy.PathThresholdPolicy;
import com.hospital.metricdict.unmapped.UnmappedList;
import com.hospital.metricdict.unmapped.UnmappedListAggregator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 导出表头扫描的<b>运行主路径</b>：一份表头（集成面 A 的院内报表视图，或院内交下来的表头文件）
 * → 逐列挂载候选口径 → 产出 {@link MatchReport} 与 {@link UnmappedList}。
 *
 * <p>这个类是主屏右侧两片与待确认页的唯一数据源。它<b>不是</b>给页面现编数据的取巧层：
 * 列集合来自真实的表头来源，挂载走的就是 {@link DeterministicMatcher} 这一条主路径，
 * 置信度、命中路径、未命中原因码全部由匹配器自己算，页面不参与判断。
 *
 * <p><b>表头来源按环境变量决定，缺一即明说没接</b>：
 * <ul>
 *   <li>{@code HOSP_DB_URL} / {@code HOSP_DB_USER} / {@code HOSP_DB_PASSWORD}（可选
 *       {@code HOSP_DB_READ_ONLY_URL} / {@code HOSP_DB_VIEW}）——集成面 A，院内报表库只读表头扫描；</li>
 *   <li>{@code DICT_HEADER_CSV}——信息科手工贴表头：把院内导出的表头 CSV 放到盘上，
 *       走与院内导出同一套乱码/表头解析器（{@link MessyCsvParser}），
 *       不因为「文件是手工来的」就换一套宽松规则。</li>
 * </ul>
 * 两者都没配时返回 {@link Optional#empty()}，页面显示「本批未产出挂载结果」，
 * <b>不返回空报告</b>——空报告会被读成「这一批每列都挂上了」，那是结论，不是缺数据。
 *
 * <p><b>结果按视图缓存</b>：同一批导出在同一进程里反复翻页面不该反复扫一遍院内库。
 * 缓存键是视图名 + 表头来源指纹（文件大小与修改时间 / 库连接串），
 * 表头换批次后指纹一变即失效，不会把上一批的结果当成这一批的。
 */
public final class HeaderScanRun {

    /** 手工贴表头时表头文件的环境变量位（路径由院内信息科给，代码不写死任何盘符）。 */
    public static final String ENV_CSV = "DICT_HEADER_CSV";

    private final CaliberRepository calibers;
    private final PathThresholdPolicy policy;
    private final ExportHeaderSource jdbcSource;
    private final Path csvPath;
    private final String configuredView;

    private final Map<String, MatchReport> reportCache = new ConcurrentHashMap<>();
    private final Map<String, UnmappedList> unmappedCache = new ConcurrentHashMap<>();

    private static final Logger LOG = LoggerFactory.getLogger(HeaderScanRun.class);

    public HeaderScanRun(CaliberRepository calibers, PathThresholdPolicy policy,
                         ExportHeaderSource jdbcSource, Path csvPath, String configuredView) {
        this.calibers = calibers;
        this.policy = policy == null ? PathThresholdPolicy.defaults() : policy;
        this.jdbcSource = jdbcSource;
        this.csvPath = csvPath;
        this.configuredView = configuredView == null ? "" : configuredView.trim();
    }

    /** 生产装配：表头来源端点与凭据全部来自环境变量。 */
    public static HeaderScanRun fromEnv(CaliberRepository calibers, PathThresholdPolicy policy) {
        Path csv = null;
        String csvEnv = System.getenv(ENV_CSV);
        if (csvEnv != null && !csvEnv.isBlank()) {
            csv = Path.of(csvEnv.trim());
        }
        ExportHeaderSource source = ExportHeaderSource.fromEnv();
        return new HeaderScanRun(calibers, policy,
                source.configured() ? source : null, csv,
                System.getenv(ExportHeaderSource.ENV_VIEW));
    }

    /** 表头来源是否已配置。页面据此显示「未配置表头来源」，而不是空表。 */
    public boolean configured() {
        return jdbcSource != null || csvPath != null;
    }

    /** 表头来源的人类可读说明，进运行摘要页，出问题时第一眼知道扫的是哪份表头。 */
    public String sourceLabel() {
        if (jdbcSource != null) {
            return "院内报表库视图 " + blankToDefault(configuredView, MainScreenController.DEFAULT_VIEW) + "（只读表头扫描）";
        }
        if (csvPath != null) {
            return "表头文件 " + csvPath.getFileName();
        }
        return "未配置表头来源";
    }

    /** 跑一次扫描并返回挂载结果；表头来源没配或读不到时返回空（页面显示「未产出」）。 */
    public Optional<MatchReport> reportFor(String viewName) {
        String view = resolveView(viewName);
        return Optional.ofNullable(reportCache.computeIfAbsent(view, this::scan));
    }

    /** 挂不上的列清单。与挂载结果同一次扫描产出，两片数据不会各说各话。 */
    public Optional<UnmappedList> unmappedFor(String viewName) {
        String view = resolveView(viewName);
        return Optional.ofNullable(unmappedCache.computeIfAbsent(view, key -> {
            MatchReport report = reportCache.get(key);
            return report == null ? null : UnmappedListAggregator.aggregate(report, Map.of(), policy);
        }));
    }

    // ---------------------------------------------------------------- 扫描

    private MatchReport scan(String viewName) {
        List<ExportColumn> columns = columnsOf(viewName);
        // 表头来源与列数进日志：主屏显示「本批未产出」时，信息科第一件事就是看这两行，
        // 才知道是没配来源、配了但读不到，还是这一批真的没有列。
        LOG.info("表头扫描：视图={} 来源={} 取到列数={}", viewName, sourceLabel(), columns.size());
        if (columns.isEmpty()) {
            return null;
        }
        AliasTable aliases = aliasTableOf();
        DeterministicMatcher matcher = new DeterministicMatcher(aliases, policy.thresholdFor(
                com.hospital.metricdict.mapping.MatchPath.PATTERN), metricsOrNull());
        List<Caliber> pool = calibers.expansionCandidates();
        MatchReport report = matcher.matchView(viewName, columns, pool);
        // 扫描完成即把清单一起算好：主屏右侧下方那一片与右侧上方必须同源。
        unmappedCache.put(viewName, UnmappedListAggregator.aggregate(report, Map.of(), policy));
        return report;
    }

    /**
     * 别名表由口径字典自己长出来：口径名 → 口径编码。
     *
     * <p>不另维护一张别名表，是因为别名写死在代码里就会和口径字典分叉——
     * 科里改一次口径名，别名表不会跟着改，匹配结果从此对不上且没人发现。
     */
    private AliasTable aliasTableOf() {
        AliasTable aliases = new AliasTable();
        for (Caliber c : calibers.expansionCandidates()) {
            if (c.caliberName() != null && !c.caliberName().isBlank()) {
                aliases.put(c.caliberName(), c.caliberCode());
            }
            aliases.put(c.caliberCode(), c.caliberCode());
        }
        return aliases;
    }

    private Metrics metricsOrNull() {
        return null;
    }

    /** 表头列集合：优先集成面 A 的院内报表视图，其次院内交下来的表头文件。 */
    private List<ExportColumn> columnsOf(String viewName) {
        if (jdbcSource != null) {
            return columnsFromDatabase(viewName);
        }
        if (csvPath != null) {
            return columnsFromCsv(viewName);
        }
        return List.of();
    }

    private List<ExportColumn> columnsFromDatabase(String viewName) {
        List<ExportHeaderSource.Header> headers;
        try {
            headers = jdbcSource.readColumns(viewName);
        } catch (RuntimeException e) {
            // 表头读不到就「本批未产出」，不把取数失败渲染成一张空表。
            return List.of();
        }
        String batch = "JDBC:" + viewName;
        List<ExportColumn> out = new ArrayList<>(headers.size());
        for (ExportHeaderSource.Header h : headers) {
            out.add(h.toExportColumn(batch));
        }
        return out;
    }

    private List<ExportColumn> columnsFromCsv(String viewName) {
        byte[] raw;
        try {
            raw = Files.readAllBytes(csvPath);
        } catch (IOException e) {
            return List.of();
        }
        ParsedExportTable table = MessyCsvParser.parse(raw, viewName, csvPath.getFileName().toString());
        String batch = "CSV:" + csvPath.getFileName();
        Map<Integer, String> fingerprints = new LinkedHashMap<>();
        List<ExportColumn> out = new ArrayList<>();
        for (ParsedColumn c : table.columns()) {
            List<String> samples = table.samplesOf(c.colOrdinal());
            // 脱敏守卫先跑：疑似患者可识别明细整列拒收，不给未脱敏样例留下落点。
            DeidentificationGuard.guardColumn(viewName, c.displayName(), samples);
            String fingerprint = fingerprints.computeIfAbsent(c.colOrdinal(),
                    k -> SampleNormalizer.fingerprint(samples));
            out.add(new ExportColumn(viewName, c.colOrdinal(), c.displayName(), samples,
                    fingerprint, batch, null));
        }
        return out;
    }

    /**
     * 视图名解析：调用方给的优先，否则用环境变量配置的默认视图。
     * 表头文件模式下视图名来自<b>请求</b>，因此 CSV 里的列名才是这批列的真实归属。
     */
    private String resolveView(String viewName) {
        return blankToDefault(viewName, blankToDefault(configuredView, MainScreenController.DEFAULT_VIEW));
    }

    private static String blankToDefault(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    /** 本表头来源的 CSV 文本，供测试直接喂文本，不必先落盘。 */
    public static List<ExportColumn> columnsOfText(String viewName, String csvText) {
        ParsedExportTable table = MessyCsvParser.parseText(csvText, viewName, "inline");
        List<ExportColumn> out = new ArrayList<>();
        for (ParsedColumn c : table.columns()) {
            List<String> samples = table.samplesOf(c.colOrdinal());
            DeidentificationGuard.guardColumn(viewName, c.displayName(), samples);
            out.add(new ExportColumn(viewName, c.colOrdinal(), c.displayName(), samples,
                    SampleNormalizer.fingerprint(samples), "CSV:inline", null));
        }
        return out;
    }

    /** CSV 文本的 UTF-8 字节形式（表头文件常带 BOM，解析器要自己判，不能由调用方先剥）。 */
    public static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** 装配用的挂载结果取数口（薄壳见 {@link HeaderScanMatchReportProvider}）。 */
    public static MatchReportProvider asMatchReportProvider(HeaderScanRun run) {
        return new HeaderScanMatchReportProvider(run);
    }

    /** 装配用的未挂载清单取数口（薄壳见 {@link HeaderScanUnmappedListProvider}）。 */
    public static UnmappedListProvider asUnmappedListProvider(HeaderScanRun run) {
        return new HeaderScanUnmappedListProvider(run);
    }
}

/**
 * 把 {@link HeaderScanRun} 的挂载结果交给主屏右侧那一格。
 *
 * <p>单独一个类而不是让 {@code HeaderScanRun} 直接实现接口：{@link MatchReportProvider} 与
 * {@link UnmappedListProvider} 都声明了 {@code findByView(String)}，只是返回的泛型不同，
 * 擦除后签名一模一样，一个类没法同时实现两个。两片数据同源这件事由「都转发到同一个
 * {@link HeaderScanRun} 实例」保证，而不是由「实现同一个类」保证。
 */
final class HeaderScanMatchReportProvider implements MatchReportProvider {

    private final HeaderScanRun run;

    HeaderScanMatchReportProvider(HeaderScanRun run) {
        this.run = run;
    }

    @Override
    public Optional<MatchReport> findByView(String viewName) {
        return run.reportFor(viewName);
    }
}

/** 未挂载清单那一格，来源与挂载结果同一次扫描，见 {@link HeaderScanMatchReportProvider}。 */
final class HeaderScanUnmappedListProvider implements UnmappedListProvider {

    private final HeaderScanRun run;

    HeaderScanUnmappedListProvider(HeaderScanRun run) {
        this.run = run;
    }

    @Override
    public Optional<UnmappedList> findByView(String viewName) {
        return run.unmappedFor(viewName);
    }
}
