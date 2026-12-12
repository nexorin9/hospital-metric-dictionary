package com.hospital.metricdict.eval;

import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.mapping.DeterministicMatcher;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.ModelFallbackMapper;
import com.hospital.metricdict.ops.Metrics;
import com.hospital.metricdict.model.ModelGateway;
import com.hospital.metricdict.model.ModelGatewayConfig;
import com.hospital.metricdict.model.OpenAiCompatibleModelGateway;
import com.hospital.metricdict.mapping.SampleNormalizer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对照评测的验收用例。
 *
 * <p>覆盖三件事：样例集规模与报告条目数对得上、报告三段指标都在、
 * <b>模型不可达时报告仍产出且降级列被明确标注且不计为挂载成功</b>。
 *
 * <p>模型端点是 {@code com.sun.net.httpserver.HttpServer} 起的 OpenAI 兼容替身，
 * 业务代码走的是真实的 {@link OpenAiCompatibleModelGateway}（真实 HTTP 出站、真实请求体、
 * 真实响应解析），替身只存在于测试数据层。
 */
class PathComparisonEvalTest {

    private static final Instant RUN_AT = Instant.parse("2026-02-18T03:20:00Z");

    @org.junit.jupiter.api.Test
    void 样例集不少于一百列且正负例齐备() {
        LabelledSampleSet set = LabelledSampleSet.standard();
        assertTrue(set.size() >= 100, "样例集列数应不少于 100，实际 " + set.size());
        assertEquals(set.size(), set.positiveCount() + set.negativeCount());
        assertTrue(set.positiveCount() > 0 && set.negativeCount() > 0, "正负例都必须有");
    }

    @org.junit.jupiter.api.Test
    void 报告条目数与样例列数一致且三段指标齐全(@org.junit.jupiter.api.io.TempDir Path tmp)
            throws IOException {
        LabelledSampleSet set = LabelledSampleSet.standard();
        PathComparisonEval eval = new PathComparisonEval(
                new DeterministicMatcher(set.aliasTable()),
                new ModelFallbackMapper(new DeterministicMatcher(set.aliasTable())));

        EvalReport report = eval.run(set, RUN_AT);
        assertEquals(set.size(), report.entryCount(), "报告条目数必须与样例列数一致");
        assertEquals(set.size(), report.columnCount());

        Path out = EvalReportWriter.write(report, tmp.resolve("out/eval/report.md"));
        assertTrue(Files.exists(out), "报告应生成在 " + out.toAbsolutePath());
        String md = Files.readString(out, StandardCharsets.UTF_8);

        assertTrue(md.contains("## 一、命中率对照"), "缺命中率段");
        assertTrue(md.contains("## 二、耗时分布"), "缺耗时段");
        assertTrue(md.contains("P50 耗时 ms") && md.contains("P95 耗时 ms"), "缺 P50/P95");
        assertTrue(md.contains("## 三、置信度分布"), "缺置信度分布段");
        for (String bin : PathMetrics.CONFIDENCE_BINS) {
            assertTrue(md.contains(bin), "置信度分档缺失：" + bin);
        }
        assertTrue(md.contains("## 六、结论"), "缺结论段");

        // 可复现凭据：样例集标识、样例列数、运行时间三者都要落在报告里
        assertTrue(md.contains(set.label()), "报告须标注样例集标识");
        assertTrue(md.contains("| 样例列数 | " + set.size() + " |"), "报告须标注样例列数");
        assertTrue(md.contains("运行时间"), "报告须标注运行时间");
    }

    @org.junit.jupiter.api.Test
    void 确定性路径在正例上可用且负例不误挂() {
        LabelledSampleSet set = LabelledSampleSet.standard();
        DeterministicMatcher det = new DeterministicMatcher(set.aliasTable());
        PathComparisonEval eval = new PathComparisonEval(det,
                new ModelFallbackMapper(new DeterministicMatcher(set.aliasTable())));

        EvalReport report = eval.run(set, RUN_AT);
        PathMetrics m = report.deterministicMetrics();

        assertEquals(set.size(), m.total());
        assertEquals(set.negativeCount(), m.negativeTotal());
        assertEquals(0, m.falsePositiveOnNegatives(),
                "ETL 技术字段负例不应被挂上口径，实际误挂 " + m.falsePositiveOnNegatives());
        // 实测基线：96 个正例里，「精确同名」与「院内俗称」两种叫法逐列挂对（EXACT 0.95 / ALIAS 0.80 均过阈值），
        // 「本期_…」「…(本月)」两种带期次或口径后缀的叫法目前低于阈值——这正是本次评测要交给阈值策略的事实，
        // 不是缺陷，因此这里按下限断言并另行逐列断言前两种叫法全对，而不是拔高数字凑一个好看的命中率。
        assertTrue(m.positiveAccuracy() >= 0.45,
                "确定性路径在正例上的命中率不应低于两成变体的下限：" + m.positiveAccuracy());
        for (EvalRow row : report.rows()) {
            String v = row.variant();
            if ("精确同名".equals(v) || "院内俗称".equals(v)) {
                assertTrue(row.deterministic().correct(),
                        "确定性路径对「" + v + "」列应当逐列挂对，实际未挂对：" + row.triple());
            }
        }
        assertTrue(m.latencyP95Ms() >= 0, "P95 须有值");
        assertTrue(report.rows().stream().allMatch(r -> r.deterministic() != null && r.model() != null),
                "每列都必须同时给出两条路径的结果");
    }

    @org.junit.jupiter.api.Test
    void 模型可达时走真实OpenAi协议并产出模型路径结果(@org.junit.jupiter.api.io.TempDir Path tmp)
            throws IOException {
        LabelledSampleSet set = LabelledSampleSet.standard();
        AtomicInteger calls = new AtomicInteger();
        try (FakeModelServer server = FakeModelServer.start(calls)) {
            ModelGateway gateway = new OpenAiCompatibleModelGateway(new ModelGatewayConfig(
                    server.baseUrl(), "test-key-not-a-real-credential", "fake-model", Duration.ofSeconds(5)));
            PathComparisonEval eval = new PathComparisonEval(
                    new DeterministicMatcher(set.aliasTable()),
                    new ModelFallbackMapper(new DeterministicMatcher(set.aliasTable()),
                            gateway, null, Metrics.NOOP));

            EvalReport report = eval.run(set, RUN_AT);
            assertTrue(calls.get() > 0, "模型可达时应当真的发出过 HTTP 请求");
            assertEquals(0, report.modelMetrics().degradedCount(),
                    "模型可达时不应有降级列");
            assertTrue(report.modelMetrics().mappedCount() > 0,
                    "模型路径应给出挂载结果，而不是全部退回确定性");

            Path out = EvalReportWriter.write(report, tmp.resolve("out/eval/report-model.md"));
            String md = Files.readString(out, StandardCharsets.UTF_8);
            assertTrue(md.contains("本次运行未触发降级"), "报告应说明本次未降级");
            assertTrue(md.contains("模型路径"), "报告须包含模型路径列");
        }
    }

    @org.junit.jupiter.api.Test
    void 模型不可达时报告仍产出且降级列被标注且不计为挂载(
            @org.junit.jupiter.api.io.TempDir Path tmp) throws IOException {
        LabelledSampleSet set = LabelledSampleSet.standard();

        // 先占一个端口再立刻停掉：拿到一个确定没人监听的地址，逼出 CONNECTION_REFUSED
        HttpServer tmpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int deadPort = tmpServer.getAddress().getPort();
        tmpServer.stop(0);

        ModelGateway gateway = new OpenAiCompatibleModelGateway(new ModelGatewayConfig(
                "http://127.0.0.1:" + deadPort, "test-key-not-a-real-credential", "fake-model",
                Duration.ofSeconds(2)));
        PathComparisonEval eval = new PathComparisonEval(
                new DeterministicMatcher(set.aliasTable()),
                new ModelFallbackMapper(new DeterministicMatcher(set.aliasTable()),
                        gateway, null, Metrics.NOOP));

        EvalReport report = eval.run(set, RUN_AT);

        // 1) 报告仍然产出，且条目数与样例列数一致
        Path out = EvalReportWriter.write(report, tmp.resolve("out/eval/report-degraded.md"));
        assertTrue(Files.exists(out), "模型不可达时报告仍须产出");
        assertEquals(set.size(), report.entryCount());

        // 2) 降级被明确标注
        assertTrue(report.degradedCount() > 0, "模型不可达时降级列数应大于 0");
        assertTrue(report.modelMetrics().degradedRatio() > 0);
        String md = Files.readString(out, StandardCharsets.UTF_8);
        assertTrue(md.contains("⚠降级"), "降级列须在明细里被标注");
        assertTrue(md.contains("降级列一律不计为挂载成功"), "报告须写明降级列不计挂载");

        // 3) 降级列绝不能被算成挂载成功
        for (EvalRow row : report.rows()) {
            if (row.model().degraded()) {
                assertFalse(row.model().mapped(),
                        "降级列 " + row.triple() + " 不得计为挂载成功");
                assertEquals("", row.model().actualCaliberCode(),
                        "降级列不得给出确定口径：" + row.triple());
            }
        }
        // 4) 确定性路径一侧不受影响，照常可用
        assertEquals(set.size(), report.deterministicMetrics().total());
        assertTrue(report.conclusion().contains("不写入主数据"), "结论须声明评测不改业务状态");
    }

    @org.junit.jupiter.api.Test
    void 评测不产生任何待发布状态() {
        LabelledSampleSet set = LabelledSampleSet.standard();
        PathComparisonEval eval = new PathComparisonEval(
                new DeterministicMatcher(set.aliasTable()),
                new ModelFallbackMapper(new DeterministicMatcher(set.aliasTable())));
        EvalReport report = eval.run(set, RUN_AT);

        // 样例集里的口径全部处于已发布，评测不得把它们往前推；报告里也没有任何状态字段
        assertTrue(set.calibers().stream().allMatch(c -> !c.isArchived()));
        for (EvalRow row : report.rows()) {
            assertNotNull(row.deterministic());
            assertNotNull(row.model());
        }
        assertFalse(EvalReportWriter.render(report).contains("已发布"),
                "评测报告不应出现推进状态的动作");
    }

    @org.junit.jupiter.api.Test
    void 空样例集直接拒绝而不是产出空报告() {
        DeterministicMatcher det = new DeterministicMatcher(LabelledSampleSet.standard().aliasTable());
        PathComparisonEval eval = new PathComparisonEval(det, new ModelFallbackMapper(det));
        LabelledSampleSet empty = LabelledSampleSet.empty();
        assertThrows(IllegalArgumentException.class, () -> eval.run(empty, RUN_AT));
    }

    @org.junit.jupiter.api.Test
    void 脱敏守卫拒收的样例不被悄悄算成未命中() {
        LabelledSampleSet set = LabelledSampleSet.standard();
        DeterministicMatcher det = new DeterministicMatcher(set.aliasTable());
        PathComparisonEval eval = new PathComparisonEval(det, new ModelFallbackMapper(det));

        // 样例值里混进身份证号形状的字符串：安全拒收必须上抛，不能降格成一列「未命中」
        List<String> leakySamples = List.of("110101199001011234");
        LabelledColumn leaky = new LabelledColumn(new ExportColumn(
                "v_fee_detail", 999, "PATIENT_ID_CARD", leakySamples,
                SampleNormalizer.fingerprint(leakySamples), "<示例批次·评测>", RUN_AT),
                "MT-IN-COST-002", "注入负例");
        LabelledSampleSet poisoned = set.withExtra(leaky);

        DictionaryException ex = assertThrows(DictionaryException.class, () -> eval.run(poisoned, RUN_AT));
        assertEquals(DictionaryErrorCode.SAMPLE_NOT_DEIDENTIFIED, ex.errorCode());
    }

    /**
     * OpenAI 兼容协议替身：只回 HTTP 与 JSON 结构，业务代码走的是真实网关实现。
     * 凭据取自测试代码写死的假值，不连任何真实端点。
     */
    private static final class FakeModelServer implements AutoCloseable {

        private final HttpServer server;

        private FakeModelServer(HttpServer server) {
            this.server = server;
        }

        static FakeModelServer start(AtomicInteger calls) throws IOException {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.createContext("/v1/chat/completions", (HttpExchange ex) -> {
                calls.incrementAndGet();
                String body;
                try (InputStream in = ex.getRequestBody()) {
                    body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                String payload = requestUserContent(body);
                String first = firstCandidate(payload, "caliber_code");
                String firstName = firstCandidate(payload, "caliber_name");
                String content = "```json\n{\"ranked\":[{\"caliber_code\":\"" + first
                        + "\",\"caliber_name\":\"" + firstName
                        + "\",\"confidence\":0.66,\"reason\":\"替身：回显首个候选\"}],"
                        + "\"explanation\":\"测试替身\"}\n```";
                String resp = "{\"id\":\"chatcmpl-fake\",\"object\":\"chat.completion\","
                        + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
                        + "\"message\":{\"role\":\"assistant\",\"content\":"
                        + quote(content) + "}}]}";
                byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
                ex.close();
            });
            s.start();
            return new FakeModelServer(s);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }

        /** 粗取 user 消息内容——测试替身不做完整 JSON 解析，只需拿到候选集首项。 */
        private static String requestUserContent(String body) {
            int i = body.indexOf("\"content\":\"", body.indexOf("\"role\":\"user\""));
            if (i < 0) {
                return "";
            }
            int start = i + "\"content\":\"".length();
            StringBuilder sb = new StringBuilder();
            for (int p = start; p < body.length(); p++) {
                char ch = body.charAt(p);
                if (ch == '\\' && p + 1 < body.length()) {
                    char nx = body.charAt(p + 1);
                    sb.append(nx == 'n' ? '\n' : nx);
                    p++;
                    continue;
                }
                if (ch == '"') {
                    break;
                }
                sb.append(ch);
            }
            return sb.toString();
        }

        /**
         * 从 user 消息里粗取候选集首个条目的某个字段。
         *
         * <p>替身不做完整 JSON 解析，但必须把 <b>caliber_code 与 caliber_name 都回出来</b>——
         * 真实网关对这两项做白名单校验，缺 {@code caliber_name} 一律 SCHEMA_INVALID。
         * 让替身把两项都填上，这条校验链才算真的被走过。
         */
        private static String firstCandidate(String userContent, String field) {
            String needle = "\"" + field + "\":\"";
            int i = userContent.indexOf(needle);
            if (i < 0) {
                return "";
            }
            int start = i + needle.length();
            int end = userContent.indexOf('"', start);
            return end < 0 ? "" : userContent.substring(start, end);
        }

        private static String quote(String s) {
            return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                    .replace("\n", "\\n").replace("\r", "\\r") + "\"";
        }
    }
}
