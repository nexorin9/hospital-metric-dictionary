package com.hospital.metricdict.metrics;

import com.hospital.metricdict.web.RuntimeSummaryController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运行指标注册与运行摘要的验收用例（Task 30）。
 *
 * <p>覆盖任务书要求的五步：注册并读回五类指标、同键按合并函数合并、摘要按「记录型/采样型」
 * 分别取数、取不到时落占位而不是报错、以及 {@link Metrics#NOOP} 下注册与读取都不抛错。
 *
 * <p>另加一条降级用例：让采样型取数口直接抛异常，端点仍须回 200 且行内
 * {@code available=false}。这条是摘要页存在的理由——信息科开会时页面不能崩。
 */
@DisplayName("运行指标注册与运行摘要")
class RuntimeMetricsTest {

    private static final Clock FIXED =
            Clock.fixed(Instant.parse("2026-10-11T02:30:00Z"), ZoneOffset.UTC);

    // ------------------------------------------------------------ 注册与读取

    @Test
    @DisplayName("五类指标注册后可读回，且数值随用例变化")
    void registersAndReadsBackFiveMetrics() {
        InMemoryMetrics metrics = new InMemoryMetrics();

        // 记录型两项：业务主路径在展开/匹配发生时写进来的值
        metrics.withLongMetric(RuntimeMetricKey.EXPAND_DURATION_MS.key(), 120L);
        metrics.withIntegerMetric(RuntimeMetricKey.EXPAND_COUNT.key(), 1);
        metrics.withMetric(RuntimeMetricKey.MAPPING_HIT_RATE.key(), 0.75d,
                (old, incoming) -> incoming);

        // 采样型三项：读摘要那一刻现场取，注册表里本来就没有它们
        RuntimeSummaryService.GaugeResult pending =
                RuntimeSummaryService.GaugeResult.ok("4 条", "本批还等着点确认");
        RuntimeSummaryService.GaugeResult reachability =
                RuntimeSummaryService.GaugeResult.ok("已连通", "术语服务本次探测可达");
        RuntimeSummaryService.GaugeResult backlog =
                RuntimeSummaryService.GaugeResult.ok("0 条", "没有待重放记录");

        RuntimeSummary summary = new RuntimeSummaryService(metrics, Map.of(
                RuntimeMetricKey.TERMINOLOGY_REACHABILITY, () -> reachability,
                RuntimeMetricKey.REPLAY_QUEUE_BACKLOG, () -> backlog
        ), Map.of(RuntimeMetricKey.PENDING_CONFIRM_COUNT, view -> pending), FIXED).summary("门诊收入月报");

        assertEquals(5, summary.rows().size(), "摘要固定五行，少一行就是界面渲染不出来");
        assertFalse(summary.degraded(), "五项都取到了，不该挂降级条：");

        Map<String, RuntimeSummary.Row> rows = byKey(summary);
        assertRow(rows, RuntimeMetricKey.EXPAND_DURATION_MS, "120 毫秒", true);
        assertRow(rows, RuntimeMetricKey.MAPPING_HIT_RATE, "75%", true);
        assertRow(rows, RuntimeMetricKey.PENDING_CONFIRM_COUNT, "4 条", true);
        assertRow(rows, RuntimeMetricKey.TERMINOLOGY_REACHABILITY, "已连通", true);
        assertRow(rows, RuntimeMetricKey.REPLAY_QUEUE_BACKLOG, "0 条", true);

        // 「数值随用例变化」：再跑一轮展开与一批匹配，摘要上的数要跟着动
        metrics.withLongMetric(RuntimeMetricKey.EXPAND_DURATION_MS.key(), 45L);
        metrics.withIntegerMetric(RuntimeMetricKey.EXPAND_COUNT.key(), 1);
        metrics.withMetric(RuntimeMetricKey.MAPPING_HIT_RATE.key(), 0.5d,
                (old, incoming) -> incoming);

        Map<String, Object> reread = metrics.getMeasurements();
        assertEquals(165L, ((Long) reread.get(RuntimeMetricKey.EXPAND_DURATION_MS.key())).longValue(),
                "同键第二次注册应按合并函数累加：120 + 45 = 165");
        assertEquals(2, ((Number) reread.get(RuntimeMetricKey.EXPAND_COUNT.key())).intValue(),
                "展开次数应从 1 累到 2");
        assertEquals(0.5d, ((Number) reread.get(RuntimeMetricKey.MAPPING_HIT_RATE.key())).doubleValue(), 1e-9,
                "命中率的合并函数是保留最近一批：0.75 应被 0.5 覆盖，而不是变成 1.25");
    }

    @Test
    @DisplayName("同键合并按调用方给的合并函数走，不替调用方决定")
    void mergesBySuppliedFunction() {
        InMemoryMetrics metrics = new InMemoryMetrics();

        metrics.withIntegerMetric("demo.sum", 3);
        metrics.withIntegerMetric("demo.sum", 4);
        assertEquals(7, metrics.getMeasurements().get("demo.sum"), "默认整数指标是求和");

        metrics.withMetric("demo.last", "甲", (old, incoming) -> incoming);
        metrics.withMetric("demo.last", "乙", (old, incoming) -> incoming);
        assertEquals("乙", metrics.getMeasurements().get("demo.last"), "保留最近一次");

        metrics.withLongMetric("demo.ms", 100L);
        metrics.withLongMetric("demo.ms", 20L);
        assertEquals(120L, metrics.getMeasurements().get("demo.ms"), "长整型默认求和");
    }

    @Test
    @DisplayName("NOOP 实例：空注册与空读取都不抛错")
    void noopNeverThrows() {
        Metrics noop = Metrics.NOOP;

        noop.withMetric("expand.duration_ms", 12L, (old, incoming) -> ((Long) old) + ((Long) incoming));
        noop.withIntegerMetric("expand.count", 1);
        noop.withLongMetric("expand.duration_ms", 3L);

        Map<String, Object> measurements = noop.getMeasurements();
        assertNotNull(measurements, "NOOP 读取也要给得出东西，不能返回 null");
        assertTrue(measurements.isEmpty(), "NOOP 不留痕：未接入采集时摘要只能显示占位");

        // 非法入参同样不得抛错：指标口一旦能抛错，它就成了新的故障源
        noop.withMetric(null, 1, (old, incoming) -> incoming);
        noop.withMetric("  ", 1, (old, incoming) -> incoming);
        noop.withMetric("k", null, (old, incoming) -> incoming);
        noop.withMetric("k", 1, null);
        noop.withIntegerMetric(null, 5);
        assertTrue(noop.getMeasurements().isEmpty(), "NOOP 忽略一切写入");

        // 未接入采集时，主路径仍要照常展开：ExpandService 默认拿的就是 NOOP
        assertEquals(0, noop.getMeasurements().size());
    }

    @Test
    @DisplayName("InMemoryMetrics 对脏入参也只丢这一次注册，不抛错")
    void inMemoryIgnoresDirtyRegistration() {
        InMemoryMetrics metrics = new InMemoryMetrics();

        metrics.withMetric(null, 1, (old, incoming) -> incoming);
        metrics.withMetric("", 1, (old, incoming) -> incoming);
        metrics.withMetric("k", null, (old, incoming) -> incoming);
        metrics.withMetric("k", 1, null);
        metrics.withIntegerMetric("  ", 1);
        assertEquals(0, metrics.size(), "键为空、值为空、合并函数为空，三种都该被跳过");

        // 类型对不上的合并（数字 + 字符串）也不该把整条注册打挂
        metrics.withMetric("mixed", 1, (old, incoming) -> incoming);
        metrics.withMetric("mixed", "x", (old, incoming) -> incoming);
        assertEquals("x", metrics.getMeasurements().get("mixed"), "后者覆盖前者");

        // 合并函数自己返回 null 同样只丢这一次注册：注册表不接受 null 值
        metrics.withMetric("zero", 1, (old, incoming) -> null);
        assertEquals(1, metrics.getMeasurements().get("zero"), "合并函数返回 null 时保留最近一次，不该抛 NPE");
    }

    @Test
    @DisplayName("命中率记成百分数（越界）时落占位，不显示「8640%」这种看着精确的错数")
    void outOfRangeHitRateIsNotShownAsAPercentage() {
        InMemoryMetrics metrics = new InMemoryMetrics();
        metrics.withMetric(RuntimeMetricKey.MAPPING_HIT_RATE.key(), 86.4d, (old, incoming) -> incoming);

        Map<String, RuntimeSummary.Row> rows =
                byKey(new RuntimeSummaryService(metrics, Map.of(), Map.of(), FIXED).summary());

        RuntimeSummary.Row row = rows.get(RuntimeMetricKey.MAPPING_HIT_RATE.key());
        assertFalse(row.available(), "越界读数不得当成有效百分比上屏");
        assertEquals("暂不可用", row.value());
        assertTrue(row.note().contains("超出 0~1"),
                "要写明是记录方把百分数当比例写了，否则信息科只会以为服务又坏了：" + row.note());
    }

    // ------------------------------------------------------------ 降级

    @Test
    @DisplayName("记录型指标没跑过时显示「暂不可用」，不落 0")
    void recordedMetricsShowPlaceholderBeforeAnyRun() {
        RuntimeSummary summary = new RuntimeSummaryService(Metrics.NOOP, Map.of(), Map.of(), FIXED)
                .summary();

        assertTrue(summary.degraded(), "一项都没跑过，摘要应标明这是降级读数");
        Map<String, RuntimeSummary.Row> rows = byKey(summary);
        assertRow(rows, RuntimeMetricKey.EXPAND_DURATION_MS, RuntimeMetricKey.EXPAND_DURATION_MS.placeholder(), false);
        assertEquals("本轮还没有跑过口径展开", rows.get(RuntimeMetricKey.EXPAND_DURATION_MS.key()).note());
        assertRow(rows, RuntimeMetricKey.MAPPING_HIT_RATE, RuntimeMetricKey.MAPPING_HIT_RATE.placeholder(), false);
        assertEquals("本轮还没有跑过列映射", rows.get(RuntimeMetricKey.MAPPING_HIT_RATE.key()).note());

        // 「没跑过」和「跑了但是 0」必须分得开
        assertFalse("0 毫秒".equals(rows.get(RuntimeMetricKey.EXPAND_DURATION_MS.key()).value()));
    }

    @Test
    @DisplayName("采样型取数抛异常时该行落占位，其余行照常出数")
    void oneFailingGaugeDoesNotTakeDownTheRow() {
        InMemoryMetrics metrics = new InMemoryMetrics();
        metrics.withLongMetric(RuntimeMetricKey.EXPAND_DURATION_MS.key(), 8L);

        RuntimeSummary summary = new RuntimeSummaryService(metrics, Map.of(
                RuntimeMetricKey.TERMINOLOGY_REACHABILITY, () -> {
                    throw new IllegalStateException("术语服务连接超时");
                },
                RuntimeMetricKey.REPLAY_QUEUE_BACKLOG,
                () -> RuntimeSummaryService.GaugeResult.ok("2 条", "写回失败后待重放")
        ), Map.of(), FIXED).summary();

        assertTrue(summary.degraded(), "有一行取不到就应标降级");
        Map<String, RuntimeSummary.Row> rows = byKey(summary);
        assertFalse(rows.get(RuntimeMetricKey.TERMINOLOGY_REACHABILITY.key()).available(),
                "抛异常的指标位不得显示成有值");
        assertTrue(rows.get(RuntimeMetricKey.TERMINOLOGY_REACHABILITY.key()).note().contains("术语服务连接超时"),
                "原因要写出来，否则信息科看到「暂不可用」也不知道该找谁");
        // 关键：同一行里别的指标不能被带下水
        assertRow(rows, RuntimeMetricKey.REPLAY_QUEUE_BACKLOG, "2 条", true);
        assertRow(rows, RuntimeMetricKey.EXPAND_DURATION_MS, "8 毫秒", true);
    }

    @Test
    @DisplayName("未配置数据源 / 未传视图名，各落各的占位原因")
    void missingGaugeAndMissingViewGetDistinctReasons() {
        RuntimeSummary summary = new RuntimeSummaryService(
                Metrics.NOOP, Map.of(), Map.of(RuntimeMetricKey.PENDING_CONFIRM_COUNT, view -> {
                    throw new AssertionError("没传视图名时不该调用这个取数口");
                }), FIXED).summary();

        Map<String, RuntimeSummary.Row> rows = byKey(summary);
        assertEquals("页面未指定报表视图名，这一行取不到",
                rows.get(RuntimeMetricKey.PENDING_CONFIRM_COUNT.key()).note(),
                "待确认条数是「这一批」的口径，没给视图就不该拿全院数糊上来");
        assertEquals("未配置该指标的数据源",
                rows.get(RuntimeMetricKey.REPLAY_QUEUE_BACKLOG.key()).note());
    }

    @Test
    @DisplayName("未产出挂载结果的批次，待确认条数落占位而不是 0 条")
    void unproducedBatchIsNotZero() {
        RuntimeSummary summary = new RuntimeSummaryService(Metrics.NOOP, Map.of(),
                Map.of(RuntimeMetricKey.PENDING_CONFIRM_COUNT,
                        view -> RuntimeSummaryService.GaugeResult.unavailable("本批未产出挂载结果，暂不列待确认")),
                FIXED).summary("门诊收入月报");

        RuntimeSummary.Row row = byKey(summary).get(RuntimeMetricKey.PENDING_CONFIRM_COUNT.key());
        assertFalse(row.available());
        assertEquals("暂不可用", row.value(), "没产出 ≠ 0 条：这两件事在科室会上会引出完全不同的下一步");
        assertEquals("本批未产出挂载结果，暂不列待确认", row.note());
    }

    // ------------------------------------------------------------ 端点

    @Test
    @DisplayName("摘要端点在指标全不可用时回 200 且行内 available=false，不回 5xx")
    void summaryEndpointDegradesInsteadOfFailing() throws Exception {
        Metrics noop = Metrics.NOOP;   // 未接入采集：什么都不记，什么都取不到
        RuntimeSummaryController controller =
                new RuntimeSummaryController(new RuntimeSummaryService(noop, Map.of(), Map.of(), FIXED), FIXED);

        ResponseEntity<RuntimeSummary> response = controller.summary(null);
        assertEquals(200, response.getStatusCode().value(), "指标取不到不是服务故障，不该回 5xx");
        RuntimeSummary body = response.getBody();
        assertNotNull(body);
        assertTrue(body.degraded());
        assertEquals(5, body.rows().size());
        for (RuntimeSummary.Row row : body.rows()) {
            assertFalse(row.available(), row.key().label() + " 不该显示成有值");
            assertEquals("暂不可用", row.value());
        }
    }

    @Test
    @DisplayName("摘要服务本身抛异常时，控制器仍回 200 五行占位")
    void endpointSurvivesServiceFailure() {
        // 用一个「一读时间就炸」的时钟把服务打成不可用：这样不用去继承 RuntimeSummaryService
        // （它是 final，继承只为测一次异常反而把类设计改了），测的仍是控制器的兜底路径。
        Clock brokenClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { throw new IllegalStateException("取数通道整个断了"); }
        };
        RuntimeSummaryService exploding =
                new RuntimeSummaryService(Metrics.NOOP, Map.of(), Map.of(), brokenClock);
        // 控制器自己那个时钟要正常：兜底分支里还要用它给降级读数打时间戳。
        RuntimeSummaryController controller = new RuntimeSummaryController(exploding, FIXED);

        RuntimeSummary body = controller.summary("门诊收入月报").getBody();
        assertNotNull(body, "控制器兜底分支也必须交出五行，不能交出 null");
        assertTrue(body.degraded());
        assertEquals(5, body.rows().size(), "崩了也要五行：少行会被读成「系统停了」");
        assertTrue(body.rows().get(0).note().contains("取数通道整个断了"));
        assertTrue(body.notice().contains("不要据此判断系统已停摆"));
    }

    @Test
    @DisplayName("页面控制器把五行、视图名、降级标志都交给模板")
    void pageHandsFiveRowsAndViewToTemplate() {
        InMemoryMetrics metrics = new InMemoryMetrics();
        metrics.withLongMetric(RuntimeMetricKey.EXPAND_DURATION_MS.key(), 31L);
        metrics.withIntegerMetric(RuntimeMetricKey.EXPAND_COUNT.key(), 1);

        RuntimeSummaryService service = new RuntimeSummaryService(metrics,
                Map.of(RuntimeMetricKey.REPLAY_QUEUE_BACKLOG,
                        () -> RuntimeSummaryService.GaugeResult.ok("0 条", "没有待重放记录")),
                Map.of(), FIXED);
        RuntimeSummaryController controller = new RuntimeSummaryController(service, FIXED);

        org.springframework.ui.ExtendedModelMap model = new org.springframework.ui.ExtendedModelMap();
        assertEquals("runtime", controller.page("门诊收入月报", model));

        @SuppressWarnings("unchecked")
        java.util.List<RuntimeSummary.Row> rows =
                (java.util.List<RuntimeSummary.Row>) model.get("rows");
        RuntimeSummary summary = (RuntimeSummary) model.get("summary");
        assertNotNull(summary);
        assertNotNull(rows);
        assertEquals(5, rows.size(), "模板要拿到完整五行，缺一行界面上就少一条");
        assertEquals("门诊收入月报", model.get("view"), "视图名要回填，供统计员看清这一批是哪一批");
        assertEquals("31 毫秒", byKey(new RuntimeSummary(summary.collectedAt(), rows,
                summary.degraded(), summary.notice()))
                .get(RuntimeMetricKey.EXPAND_DURATION_MS.key()).value());
    }

    // ------------------------------------------------------------ 小工具

    private static Map<String, RuntimeSummary.Row> byKey(RuntimeSummary summary) {
        Map<String, RuntimeSummary.Row> rows = new LinkedHashMap<>();
        summary.rows().forEach(row -> rows.put(row.key().key(), row));
        return rows;
    }

    private static void assertRow(Map<String, RuntimeSummary.Row> rows, RuntimeMetricKey key,
                                   String expectedValue, boolean expectedAvailable) {
        RuntimeSummary.Row row = rows.get(key.key());
        assertNotNull(row, "摘要里少了 " + key.label() + " 这一行");
        assertEquals(expectedAvailable, row.available(), key.label() + " 的可用状态不对");
        assertEquals(expectedValue, row.value(), key.label() + " 上屏值不对");
        assertEquals(row.isPlaceholder(), !expectedAvailable, key.label() + " 的占位样式应与可用状态一致");
    }
}
