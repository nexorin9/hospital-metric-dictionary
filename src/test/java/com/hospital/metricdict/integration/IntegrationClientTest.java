package com.hospital.metricdict.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.SampleNormalizer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 集成面 A / B 的协议兼容性测试。
 *
 * <p><b>替身边界（勿当成最终集成面）</b>：
 * <ul>
 *   <li>A 面用 H2 文件库代替院内真实报表库（达梦 / MySQL / SQL Server 等），
 *       连接属性、列序、只读拒绝行为一致（file 库才真正执行连接串上的
 *       {@code ACCESS_MODE_DATA=r}，与院内只读账号同形），但<b>没有实连任何院内生产库</b>；
 *       正式对接位仍是 {@code HOSP_DB_URL} 等环境变量指的真实 JDBC 端点。</li>
 *   <li>B 面用注入的 {@link FhirTerminologyOperations.Transport} 夹具代替院内真实
 *       FHIR R4 术语服务；请求构造与出参解析走的是真实产品代码，
 *       只有一次 HTTP 往返被替身接管；正式对接位是 {@code TERMINOLOGY_BASE_URL}。</li>
 * </ul>
 */
@DisplayName("只读对接层 A（JDBC 表头与样例值）与 B（FHIR R4 $expand / $translate）")
class IntegrationClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 夹具用的脱敏码表 system，不指向任何真实机构。 */
    private static final String SYSTEM_VENDOR = "urn:example:vendor-code";
    private static final String SYSTEM_HOSPITAL = "urn:example:hospital-code";

    @TempDir
    Path tempDir;

    private String jdbcUrl;
    private ExportHeaderSource source;

    @BeforeEach
    @DisplayName("准备一张脱敏的院内导出视图（H2 文件库替身，仅测试数据层）")
    void setUp() throws SQLException {
        // 用 H2 文件库而不是 mem 库：H2 只对 file 库真正执行连接串上的 ACCESS_MODE_DATA=r，
        // mem 库会静默忽略该设置、且 setReadOnly(true) 不生效，那样就测不到"引擎真的拒写"，
        // 只能测到上层自觉。file 库才有与达梦 / Oracle 等院内只读账号同形的引擎级拒写行为。
        jdbcUrl = "jdbc:h2:file:" + tempDir.resolve("fee_db_" + UUID.randomUUID())
                .toString().replace('\\', '/');
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(jdbcUrl);
        ds.setUser("sa");
        ds.setPassword("");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t_fee_demo ("
                    + "\"fee_item_code\" VARCHAR(32), "
                    + "\"fee_amount\" DECIMAL(14,2), "
                    + "\"dept_name\" VARCHAR(64))");
            st.execute("INSERT INTO t_fee_demo VALUES ('<示例费用编码A>', 1200.00, '内科')");
            st.execute("INSERT INTO t_fee_demo VALUES ('<示例费用编码B>', 350.50, '外科')");
            st.execute("INSERT INTO t_fee_demo VALUES ('<示例费用编码C>', 88.00, '内科')");
            st.execute("CREATE VIEW \"v_fee_detail_demo\" AS SELECT * FROM t_fee_demo");
        }
        source = ExportHeaderSource.of(jdbcUrl, "sa", "", "v_fee_detail_demo");
    }

    // ============================================================ 集成面 A

    @Test
    @DisplayName("A 面：读出列序、列名、逐列样例值与样例指纹")
    void readColumns_returnsOrdinalsNamesSamplesAndFingerprint() {
        List<ExportHeaderSource.Header> headers = source.readColumns("v_fee_detail_demo");

        assertEquals(3, headers.size(), "应读出导出视图的全部 3 列");
        assertEquals(List.of("fee_item_code", "fee_amount", "dept_name"),
                headers.stream().map(ExportHeaderSource.Header::colName).toList(),
                "列序即导出顺序，是列实体绑定三元组的一部分，不能被排序打乱");
        assertEquals(List.of(1, 2, 3),
                headers.stream().map(ExportHeaderSource.Header::colOrdinal).toList());

        ExportHeaderSource.Header code = headers.get(0);
        assertEquals(List.of("<示例费用编码A>", "<示例费用编码B>", "<示例费用编码C>"),
                code.sampleValues(), "样例按列取，最多 MAX_SAMPLE_PER_COLUMN 条且不整表拖入内存");
        assertTrue(code.sampleValues().size() <= ExportHeaderSource.MAX_SAMPLE_PER_COLUMN);

        assertEquals(SampleNormalizer.fingerprint(code.sampleValues()), code.sampleFingerprint(),
                "指纹必须能由样例值复算出来，供下次导入时校验列形态有没有变");
        assertEquals(40, code.sampleFingerprint().length(), "SHA-1 十六进制小写应为 40 位");

        ExportHeaderSource.Header dept = headers.get(2);
        assertEquals(List.of("内科", "外科", "内科"), dept.sampleValues(),
                "重复取值不去重：要看出这一列的取值序列形态，不只是集合");
    }

    @Test
    @DisplayName("A 面：只读连接上发写语句被数据库直接拒（引擎级只读已生效）")
    void readOnlyConnection_rejectsWriteStatement() throws SQLException {
        assertTrue(source.engineLevelReadOnly(),
                "未配置只读账号时靠连接串上的 ACCESS_MODE_DATA=r，应当拿到引擎级只读");
        assertTrue(source.resolvedReadOnlyUrl().contains("ACCESS_MODE_DATA=r"));

        try (Connection c = source.openReadOnlyConnection()) {
            assertTrue(c.isReadOnly(), "连接须置为只读");

            DictionaryException e = assertThrows(DictionaryException.class,
                    () -> source.guardWrite(c,
                            "INSERT INTO t_fee_demo VALUES ('<示例费用编码D>', 1.00, '内科')"),
                    "只读连接上的写语句必须被数据库拒，不能靠上层自觉不发");

            assertEquals(DictionaryErrorCode.DB_READ_ONLY_VIOLATION, e.errorCode());
        }
    }

    @Test
    @DisplayName("A 面：只读保证分三层说清楚，不假装一定拿到引擎级只读")
    void readOnlyGuarantee_isReportedHonestly() {
        ExportHeaderSource withAccount = ExportHeaderSource.withReadOnlyUrl(jdbcUrl, "sa", "",
                jdbcUrl + ";ACCESS_MODE_DATA=r");
        assertTrue(withAccount.engineLevelReadOnly(), "院方给了只读账号连接串时同样算只读已保证");
        assertTrue(withAccount.resolvedReadOnlyUrl().contains("ACCESS_MODE_DATA=r"));

        assertEquals("", ExportHeaderSource.of("", null, null, "").resolvedReadOnlyUrl(),
                "没配连接串就不拼只读连接串");
        assertFalse(ExportHeaderSource.of("", null, null, "").configured());
    }

    @Test
    @DisplayName("A 面：未配置 / 驱动缺失 / 视图不存在 三种失败各给可读错误，不回落本地样例表")
    void unreadableSource_givesReadableErrors() {
        DictionaryException notConfigured = assertThrows(DictionaryException.class,
                () -> ExportHeaderSource.of("", null, null, "").readColumns("v_fee_detail_demo"));
        assertEquals(DictionaryErrorCode.DB_NOT_CONFIGURED, notConfigured.errorCode());
        assertTrue(notConfigured.getMessage().contains(ExportHeaderSource.ENV_URL),
                "错误消息要指明该配哪个环境变量");

        DictionaryException noDriver = assertThrows(DictionaryException.class,
                () -> ExportHeaderSource.driverClassNameFor("jdbc:no-such-db://hosp/x"));
        assertEquals(DictionaryErrorCode.DB_DRIVER_MISSING, noDriver.errorCode());

        DictionaryException noView = assertThrows(DictionaryException.class,
                () -> source.readColumns("v_not_exist_demo"));
        assertEquals(DictionaryErrorCode.DB_VIEW_NOT_FOUND, noView.errorCode());
    }

    @Test
    @DisplayName("A 面：按连接串 scheme 选驱动，视图名不接受拼接表达式")
    void driverSelectionAndViewNameGuard() {
        assertEquals("com.mysql.cj.jdbc.Driver", ExportHeaderSource.driverClassNameFor("jdbc:mysql://10.0.0.9:3306/rpt"));
        assertEquals("org.h2.Driver", ExportHeaderSource.driverClassNameFor(jdbcUrl));
        assertEquals("dm.jdbc.driver.DmDriver", ExportHeaderSource.driverClassNameFor("jdbc:dm://10.0.0.9:5236/RPT"));
        assertEquals("com.microsoft.sqlserver.jdbc.SQLServerDriver",
                ExportHeaderSource.driverClassNameFor("jdbc:sqlserver://10.0.0.9:1433;databaseName=rpt"));
        assertEquals("mysql", ExportHeaderSource.schemeOf("jdbc:mysql://h/rpt"));
        assertEquals("h2", ExportHeaderSource.schemeOf(jdbcUrl), "子协议取 jdbc: 之后那一段，否则永远选不出驱动");

        assertEquals("`fee_amount`", ExportHeaderSource.quoteIdentifier("fee_amount", "mysql"));
        assertEquals("\"fee_amount\"", ExportHeaderSource.quoteIdentifier("fee_amount", "h2"));

        DictionaryException injected = assertThrows(DictionaryException.class,
                () -> source.readColumns("v_demo WHERE 1=1; DROP TABLE t_fee_demo--"));
        assertEquals(DictionaryErrorCode.INVALID_FIELD, injected.errorCode());
    }

    @Test
    @DisplayName("A 面：样例值疑似患者可识别明细时整列拒收")
    void sampleWithIdentifiableValue_isRejected() throws SQLException {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(jdbcUrl);
        ds.setUser("sa");
        ds.setPassword("");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t_contact_demo (\"col_label\" VARCHAR(64))");
            st.execute("INSERT INTO t_contact_demo VALUES ('<示例联系标签>')");
            st.execute("INSERT INTO t_contact_demo VALUES ('13800000000')");
            st.execute("CREATE VIEW \"v_contact_demo\" AS SELECT * FROM t_contact_demo");
        }

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> source.readColumns("v_contact_demo"));
        assertEquals(DictionaryErrorCode.SAMPLE_NOT_DEIDENTIFIED, e.errorCode());
        assertFalse(e.getMessage().contains("13800000000"), "错误消息不得回显样例明文，否则日志本身成了泄露面");
    }

    // ============================================================ 集成面 B：$expand

    @Test
    @DisplayName("B 面：$expand 请求体是 FHIR R4 Parameters，valueSet + includeDesignations")
    void expandRequest_isFhirParameters() throws Exception {
        JsonNode req = ops(recordingFixture(expandBody())).buildExpandRequest(
                "urn:example:valueset:hospital-metric", true);

        assertEquals("Parameters", req.path("resourceType").asText());
        assertEquals("urn:example:valueset:hospital-metric", paramValue(req, "valueSet").asText());
        assertTrue(paramValue(req, "includeDesignations").asBoolean(),
                "口径名多半是中文，不带 designation 候选集只剩编码，界面没法给人看");
        assertTrue(req.path("parameter").isArray());
        req.path("parameter").forEach(p -> assertTrue(p.has("name"), "Parameters 每个 parameter 都必须带 name"));
    }

    @Test
    @DisplayName("B 面：$expand 出参按 name 以 return 开头的 0..* 逐条读，并校验 total")
    void expand_parsesReturnListAndChecksTotal() {
        FhirTerminologyOperations ops = ops(recordingFixture(expandBody()));
        FhirTerminologyOperations.ExpandResult r = ops.expand("urn:example:valueset:hospital-metric");

        assertEquals(3, r.total());
        assertEquals(3, r.codings().size(), "0..* 结果项应逐条读全");
        assertEquals("HMD-C001", r.codings().get(0).code());
        assertEquals("出院人次", r.codings().get(0).display());
        assertEquals(SYSTEM_HOSPITAL, r.codings().get(0).system());
        assertEquals("HMD-C003", r.codings().get(2).codingText(),
                "codingText 兜底给界面看：对端没给 display 时至少还有编码可显示");
    }

    @Test
    @DisplayName("B 面：$expand 请求打到 {base}/ValueSet/$expand，带 FHIR JSON 头与 Bearer 凭据位")
    void expand_postsToFhirEndpointWithHeaders() {
        List<String> seenUrl = new ArrayList<>();
        List<Map<String, String>> seenHeaders = new ArrayList<>();
        FhirTerminologyOperations.Transport t = (url, body, headers) -> {
            seenUrl.add(url);
            seenHeaders.add(new LinkedHashMap<>(headers));
            return new FhirTerminologyOperations.Response(200, expandBody());
        };
        FhirTerminologyOperations.of("https://terms.example-hospital.test/fhir/", "测试令牌占位",
                Duration.ofSeconds(2), t).expand("urn:example:valueset:hospital-metric");

        assertEquals(List.of("https://terms.example-hospital.test/fhir/ValueSet/$expand"), seenUrl,
                "base 末尾多一个斜杠不能拼出 //ValueSet");
        Map<String, String> h = seenHeaders.get(0);
        assertEquals("application/fhir+json; charset=utf-8", h.get("Content-Type"));
        assertEquals("application/fhir+json", h.get("Accept"));
        assertEquals("Bearer 测试令牌占位", h.get("Authorization"));
    }

    @Test
    @DisplayName("B 面：$expand 的 total 与 return 条数不一致时整体拒绝，不返回部分结果")
    void expand_totalMismatch_isRejected() {
        String truncated = expandBody().replace("valueInteger\" : 3", "valueInteger\" : 9");
        FhirTerminologyOperations ops = ops(recordingFixture(truncated));

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> ops.expand("urn:example:valueset:hospital-metric"));
        assertEquals(DictionaryErrorCode.TERMS_TOTAL_MISMATCH, e.errorCode(),
                "截断的展开结果会让某列看起来没有候选口径，真实原因是对端没取完");
    }

    @Test
    @DisplayName("B 面：ValueSet 引用必须是规范 URL 或 urn，不接受拼出来的一串")
    void expand_rejectsNonCanonicalValueSet() {
        FhirTerminologyOperations ops = ops(recordingFixture(expandBody()));
        assertEquals(DictionaryErrorCode.MISSING_FIELD,
                assertThrows(DictionaryException.class, () -> ops.buildExpandRequest(" ", true)).errorCode());
        assertEquals(DictionaryErrorCode.INVALID_FIELD,
                assertThrows(DictionaryException.class, () -> ops.buildExpandRequest("院内口径集", true)).errorCode());
    }

    // ============================================================ 集成面 B：$translate

    @Test
    @DisplayName("B 面：$translate 请求带 system/targetSystem/code/mode 四参数")
    void translateRequest_carriesFourParams() throws Exception {
        JsonNode req = ops(recordingFixture(translateBody())).buildTranslateRequest(
                SYSTEM_VENDOR, SYSTEM_HOSPITAL, "F001", FhirTerminologyOperations.MODE_CODE_TO_CONCEPT);

        assertEquals("Parameters", req.path("resourceType").asText());
        assertEquals(SYSTEM_VENDOR, paramValue(req, "system").asText());
        assertEquals(SYSTEM_HOSPITAL, paramValue(req, "targetSystem").asText());
        assertEquals("F001", paramValue(req, "code").asText());
        assertEquals("code-to-concept", paramValue(req, "mode").asText());
    }

    @Test
    @DisplayName("B 面：reverse 语义按 FHIR R4 反过来，源/目标码表互换，模式用 both")
    void translateRequest_reverseSwapsSystems() throws Exception {
        JsonNode req = ops(recordingFixture(translateBody())).buildTranslateRequest(
                SYSTEM_VENDOR, SYSTEM_HOSPITAL, "出院人次", "reverse");

        assertEquals(SYSTEM_HOSPITAL, paramValue(req, "system").asText(),
                "reverse 下 system 放目标码表；写反了会把所有列挂到错误口径上");
        assertEquals(SYSTEM_VENDOR, paramValue(req, "targetSystem").asText());
        assertEquals("both", paramValue(req, "mode").asText());
    }

    @Test
    @DisplayName("B 面：$translate 请求打到 {base}/ConceptMap/{id}/$translate，id 需 URL 编码")
    void translate_postsToConceptMapEndpoint() {
        List<String> seenUrl = new ArrayList<>();
        FhirTerminologyOperations.Transport t = (url, body, headers) -> {
            seenUrl.add(url);
            return new FhirTerminologyOperations.Response(200, translateBody());
        };
        FhirTerminologyOperations.of("https://terms.example-hospital.test/fhir", "", Duration.ofSeconds(2), t)
                .translate("vendor to hospital/fy1", SYSTEM_VENDOR, SYSTEM_HOSPITAL, "F001",
                        FhirTerminologyOperations.MODE_CODE_TO_CONCEPT);

        assertEquals(List.of("https://terms.example-hospital.test/fhir/ConceptMap/vendor+to+hospital%2Ffy1/$translate"),
                seenUrl, "ConceptMap id 含空格与斜杠时必须编码，否则请求打到别的路径上");
    }

    @Test
    @DisplayName("B 面：$translate 出参按 name 以 return 开头的 0..* 逐条读 valueCoding")
    void translate_parsesZeroToManyCodings() {
        FhirTerminologyOperations ops = ops(recordingFixture(translateBody()));
        FhirTerminologyOperations.TranslateResult r = ops.translate("cm-demo",
                SYSTEM_VENDOR, SYSTEM_HOSPITAL, "F001", FhirTerminologyOperations.MODE_CODE_TO_CONCEPT);

        assertEquals("cm-demo", r.conceptMapId());
        assertEquals(2, r.total());
        assertEquals(2, r.codings().size());
        assertEquals(SYSTEM_HOSPITAL, r.codings().get(0).system());
        assertEquals("equivalent", r.codings().get(0).equivalence(),
                "等价关系要带出来：非等价映射不能当作可直接挂载的口径");
        assertEquals("equivalent", r.codings().get(1).equivalence());
    }

    @Test
    @DisplayName("B 面：$translate 缺 ConceptMap id 或缺码表时拒绝自行猜测")
    void translate_missingFields_areRejected() {
        FhirTerminologyOperations ops = ops(recordingFixture(translateBody()));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, assertThrows(DictionaryException.class,
                () -> ops.translate(" ", SYSTEM_VENDOR, SYSTEM_HOSPITAL, "F001",
                        FhirTerminologyOperations.MODE_BOTH)).errorCode());
        assertEquals(DictionaryErrorCode.MISSING_FIELD, assertThrows(DictionaryException.class,
                () -> ops.buildTranslateRequest(SYSTEM_VENDOR, "", "F001",
                        FhirTerminologyOperations.MODE_BOTH)).errorCode());
        assertEquals(DictionaryErrorCode.MISSING_FIELD, assertThrows(DictionaryException.class,
                () -> ops.buildTranslateRequest(SYSTEM_VENDOR, SYSTEM_HOSPITAL, "",
                        FhirTerminologyOperations.MODE_BOTH)).errorCode());
    }

    // ============================================================ 集成面 B：未配置与故障

    @Test
    @DisplayName("B 面：未配置 TERMINOLOGY_BASE_URL 时两个入口都 TERMS_NOT_CONFIGURED，且不发起任何请求")
    void unconfigured_neverFallsBackToLocalFake() {
        AtomicInteger calls = new AtomicInteger();
        FhirTerminologyOperations.Transport t = (url, body, headers) -> {
            calls.incrementAndGet();
            return new FhirTerminologyOperations.Response(200, expandBody());
        };
        FhirTerminologyOperations ops = FhirTerminologyOperations.of("", "", Duration.ofSeconds(2), t);

        assertFalse(ops.configured());
        assertEquals(DictionaryErrorCode.TERMS_NOT_CONFIGURED,
                assertThrows(DictionaryException.class, () -> ops.expand("urn:example:valueset:x")).errorCode());
        assertEquals(DictionaryErrorCode.TERMS_NOT_CONFIGURED,
                assertThrows(DictionaryException.class, () -> ops.translate("cm-demo",
                        SYSTEM_VENDOR, SYSTEM_HOSPITAL, "F001",
                        FhirTerminologyOperations.MODE_BOTH)).errorCode());
        assertEquals(0, calls.get(), "未配置时一个字节都不该发出去，更不能回落本地假码表");
        assertTrue(assertThrows(DictionaryException.class,
                () -> ops.expand("urn:example:valueset:x")).getMessage()
                .contains(FhirTerminologyOperations.ENV_BASE_URL));
    }

    @Test
    @DisplayName("B 面：对端不可达 / 4xx / 非 Parameters 响应各归各的错误码")
    void failures_mapToDistinctErrorCodes() {
        assertEquals(DictionaryErrorCode.TERMS_UNREACHABLE, assertThrows(DictionaryException.class,
                () -> ops((url, body, headers) -> {
                    throw new java.net.ConnectException("连接超时");
                }).expand("urn:example:valueset:x")).errorCode());

        assertEquals(DictionaryErrorCode.TERMS_CLIENT_ERROR, assertThrows(DictionaryException.class,
                () -> ops(fixtureReturning(404, "{\"resourceType\":\"OperationOutcome\"}"))
                        .expand("urn:example:valueset:x")).errorCode());

        assertEquals(DictionaryErrorCode.TERMS_SERVER_ERROR, assertThrows(DictionaryException.class,
                () -> ops(fixtureReturning(503, "服务暂不可用")).expand("urn:example:valueset:x")).errorCode());

        assertEquals(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED, assertThrows(DictionaryException.class,
                () -> ops(fixtureReturning(200, "{\"resourceType\":\"ValueSet\"}"))
                        .expand("urn:example:valueset:x")).errorCode(),
                "resourceType 不是 Parameters 就不能按猜测取值");

        assertEquals(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED, assertThrows(DictionaryException.class,
                () -> ops(fixtureReturning(200, "不是 JSON")).translate("cm-demo",
                        SYSTEM_VENDOR, SYSTEM_HOSPITAL, "F001",
                        FhirTerminologyOperations.MODE_BOTH)).errorCode());

        assertEquals(DictionaryErrorCode.TERMS_TOTAL_MISMATCH, assertThrows(DictionaryException.class,
                () -> ops(fixtureReturning(200, translateBody().replace("valueInteger\" : 2", "valueInteger\" : 5")))
                        .translate("cm-demo", SYSTEM_VENDOR, SYSTEM_HOSPITAL, "F001",
                                FhirTerminologyOperations.MODE_BOTH)).errorCode());
    }

    @Test
    @DisplayName("B 面：带出 baseUrl 与 token 但凭据不进诊断摘要明文")
    void credentialsAreNotEchoedInResults() {
        FhirTerminologyOperations ops = FhirTerminologyOperations.of("https://terms.example-hospital.test/fhir",
                "测试令牌占位", Duration.ofSeconds(2), recordingFixture(expandBody()));
        ops.expand("urn:example:valueset:hospital-metric");

        assertEquals("https://terms.example-hospital.test/fhir", ops.baseUrl());
        String dump = ops.expand("urn:example:valueset:hospital-metric").toString();
        assertFalse(dump.contains("测试令牌占位"), "解析结果里不能回显凭据");
        assertNotNull(MAPPER.valueToTree(ops.expand("urn:example:valueset:hospital-metric")));
    }

    // ------------------------------------------------------------------ 夹具

    private static FhirTerminologyOperations ops(FhirTerminologyOperations.Transport t) {
        return FhirTerminologyOperations.of("https://terms.example-hospital.test/fhir", "",
                Duration.ofSeconds(2), t);
    }

    private static FhirTerminologyOperations.Transport fixtureReturning(int status, String body) {
        return (url, b, headers) -> new FhirTerminologyOperations.Response(status, body);
    }

    private static FhirTerminologyOperations.Transport recordingFixture(String body) {
        return fixtureReturning(200, body);
    }

    /** 取 Parameters 里某个入参的值节点（valueString / valueBoolean 等），缺参数返回 null。 */
    private static JsonNode paramValue(JsonNode parameters, String name) {
        for (JsonNode p : parameters.path("parameter")) {
            if (!name.equals(p.path("name").asText())) {
                continue;
            }
            Iterator<String> fields = p.fieldNames();
            while (fields.hasNext()) {
                String field = fields.next();
                if (!"name".equals(field)) {
                    return p.path(field);
                }
            }
        }
        return null;
    }

    /** $expand 出参夹具：3 条候选概念 + total=3（脱敏 code / display）。 */
    private static String expandBody() {
        return """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "return", "valueSet": { "resourceType": "ValueSet", "expansion": {
                        "contains": [
                          { "system": "%s", "code": "HMD-C001", "display": "出院人次" },
                          { "system": "%s", "code": "HMD-C002", "display": "门急诊人次" },
                          { "system": "%s", "code": "HMD-C003" }
                        ] } } },
                    { "name": "total", "valueInteger" : 3 }
                  ]
                }
                """.formatted(SYSTEM_HOSPITAL, SYSTEM_HOSPITAL, SYSTEM_HOSPITAL);
    }

    /** $translate 出参夹具：2 条 valueCoding + total=2。 */
    private static String translateBody() {
        return """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "return", "valueCoding": {
                        "system": "%s", "code": "HMD-C001", "display": "出院人次", "equivalence": "equivalent" } },
                    { "name": "return", "valueCoding": {
                        "system": "%s", "code": "HMD-C001-OUT", "display": "出院人次（含外转）", "equivalence": "equivalent" } },
                    { "name": "total", "valueInteger" : 2 }
                  ]
                }
                """.formatted(SYSTEM_HOSPITAL, SYSTEM_HOSPITAL);
    }
}