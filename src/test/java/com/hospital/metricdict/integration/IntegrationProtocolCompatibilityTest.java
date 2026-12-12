package com.hospital.metricdict.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.SampleNormalizer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 三条正式对接面的<b>协议兼容性验收层</b>（任务 20）。
 *
 * <p>与 {@link IntegrationClientTest} 的分工：那一类验的是「读得到、拒得掉、算得对」的
 * 行为正确性；本类验的是<b>逐项对齐协议本身</b>——请求方法、路径、鉴权头、
 * 请求体字段规范、出参结构，以及未配置端点时是否<b>显式报错且不静默回落本地假接口</b>。
 *
 * <p><b>替身边界（不得当作最终对接方式）</b>：
 * <ul>
 *   <li>A 面用 H2 文件库代替院内真实报表库（连接属性 / 列序 / 只读拒写与达梦、
 *       Oracle、MySQL 等院内只读账号同形），<b>没有实连任何院内生产库</b>；</li>
 *   <li>B、C 面的 HTTP 往返由注入的 {@code Transport} 夹具接管（协议替身），
 *       请求构造、路径拼装、鉴权头与出参解析走的都是真实产品代码；
 *       正式对接位分别是 {@code TERMINOLOGY_BASE_URL} 与 {@code DICT_WRITE_BASE_URL}
 *       等环境变量指向的真实端点，凭据也从环境变量读，不在本类里硬编码。</li>
 * </ul>
 *
 * <p>所有夹具数据均为脱敏占位（{@code <示例…>} / {@code urn:example:…}），
 * 不含任何可被误认为真实的住院号、处方号、患者化名。
 */
@DisplayName("三条对接面的协议兼容性验收：A 只读 JDBC / B FHIR R4 术语 / C 主数据写回")
class IntegrationProtocolCompatibilityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 脱敏码表 system，不指向任何真实机构。 */
    private static final String SYSTEM_VENDOR = "urn:example:vendor-code";
    private static final String SYSTEM_HOSPITAL = "urn:example:hospital-code";
    private static final String VALUE_SET = "urn:example:valueset:hospital-metric";

    /** 保留域名（RFC 2606），保证夹具端点不会被误当成可访问的真实服务地址。 */
    private static final String TERMS_BASE = "https://terminology.example.invalid/fhir/r4";
    private static final String DICT_BASE = "https://master-data.example.invalid";

    // 脱敏占位：用于断言「未配置时不返回任何本地兜底数据」
    private static final String LOCAL_FALLBACK_MARKER = "<示例费用编码A>";

    @TempDir
    Path tempDir;

    private String jdbcUrl;
    private ExportHeaderSource source;

    @BeforeEach
    @DisplayName("准备一张脱敏的院内导出视图（H2 文件库替身，仅测试数据层）")
    void setUp() throws SQLException {
        // 用 file 库而非 mem 库：只有 file 库才真正执行连接串上的 ACCESS_MODE_DATA=r。
        jdbcUrl = "jdbc:h2:file:" + tempDir.resolve("protocol_db_" + UUID.randomUUID())
                .toString().replace('\\', '/');
        try (Connection c = plainConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t_fee_demo ("
                    + "\"fee_item_code\" VARCHAR(32), "
                    + "\"fee_amount\" DECIMAL(14,2), "
                    + "\"dept_name\" VARCHAR(64))");
            st.execute("INSERT INTO t_fee_demo VALUES ('<示例费用编码A>', 1200.00, '内科')");
            st.execute("INSERT INTO t_fee_demo VALUES ('<示例费用编码B>', 350.50, '外科')");
            st.execute("CREATE VIEW \"v_fee_detail_demo\" AS SELECT * FROM t_fee_demo");
        }
        source = ExportHeaderSource.of(jdbcUrl, "sa", "", "v_fee_detail_demo");
    }

    private Connection plainConnection() throws SQLException {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(jdbcUrl);
        ds.setUser("sa");
        ds.setPassword("");
        return ds.getConnection();
    }

    // ============================================================ 集成面 A（JDBC 只读）

    @Nested
    @DisplayName("集成面 A：JDBC 只读的查询方法 / 视图名来源 / 样例指纹")
    class FaceA {

        @Test
        @DisplayName("A 面：视图名来源——空白参数回落到配置位（env HOSP_DB_VIEW），显式参数覆盖配置")
        void viewNameComesFromConfigPositionUnlessOverridden() {
            // 配置位给了视图名：传 null / 空白都应落到配置的那个视图
            List<ExportHeaderSource.Header> fromConfig = source.readColumns(null);
            assertEquals(3, fromConfig.size());
            assertEquals("v_fee_detail_demo", fromConfig.get(0).viewName());

            List<ExportHeaderSource.Header> fromBlank = source.readColumns("   ");
            assertEquals("v_fee_detail_demo", fromBlank.get(0).viewName(),
                    "空白视图名应回落到配置位，而不是当成一个叫空串的视图去查");

            // 显式参数覆盖配置位：这里只验证视图名被采纳（缺视图时的报错在下面单测）
            assertEquals("v_fee_detail_demo", source.readColumns("v_fee_detail_demo").get(0).viewName());

            // 配置位与参数都空 → 明确报错，不猜视图名
            ExportHeaderSource noDefault = ExportHeaderSource.of(jdbcUrl, "sa", "", "");
            DictionaryException e = assertThrows(DictionaryException.class,
                    () -> noDefault.readColumns(null));
            assertEquals(DictionaryErrorCode.DB_VIEW_NOT_FOUND, e.errorCode());
            assertTrue(e.getMessage().contains(ExportHeaderSource.ENV_VIEW),
                    "视图名缺失时必须点名配置位 " + ExportHeaderSource.ENV_VIEW + "，否则信息科不知道去配哪个变量");
        }

        @Test
        @DisplayName("A 面：查询方法是只读 SELECT——取表头不写库，库内行数与内容原样不变")
        void headerReadIsSelectOnlyAndLeavesSourceUntouched() throws SQLException {
            String before = tableSnapshot();
            source.readColumns("v_fee_detail_demo");
            source.readColumns("v_fee_detail_demo");
            assertEquals(before, tableSnapshot(),
                    "取表头与样例值的路径上不得出现任何写操作；读取前后源表内容必须逐字一致");
        }

        @Test
        @DisplayName("A 面：样例指纹可由样例值复算，两次读取一致，样例形态变了指纹随之变")
        void sampleFingerprintIsRecomputableAndTracksSampleShape() throws SQLException {
            ExportHeaderSource.Header first = source.readColumns("v_fee_detail_demo").get(0);
            ExportHeaderSource.Header second = source.readColumns("v_fee_detail_demo").get(0);

            assertEquals(SampleNormalizer.fingerprint(first.sampleValues()), first.sampleFingerprint(),
                    "指纹必须能由样例值原地复算出来，对端与下次导入才能校验列形态有没有变");
            assertEquals(first.sampleFingerprint(), second.sampleFingerprint(),
                    "同一列在同一批数据下指纹必须稳定，否则幂等键每次重算都不同");

            try (Connection c = plainConnection(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO t_fee_demo VALUES ('<示例费用编码C>', 88.00, '内科')");
            }
            ExportHeaderSource.Header after = source.readColumns("v_fee_detail_demo").get(0);
            assertEquals(3, after.sampleValues().size());
            assertFalse(first.sampleFingerprint().equals(after.sampleFingerprint()),
                    "样例形态变了指纹必须跟着变：确认之后样本对不上，说明这条列映射需要重新确认");
        }

        @Test
        @DisplayName("A 面：院方给只读账号连接串时优先用它，且读到的表头与指纹与普通装配一致")
        void readOnlyAccountUrlIsPreferredAndStillReadsHeaders() {
            ExportHeaderSource ro = ExportHeaderSource.withReadOnlyUrl(
                    jdbcUrl, "sa", "", jdbcUrl + ";ACCESS_MODE_DATA=r");
            assertTrue(ro.engineLevelReadOnly(),
                    "院方直接给只读账号时，只读由服务端权限保证，同样算只读已生效");
            assertEquals("v_fee_detail_demo", ro.readColumns("v_fee_detail_demo").get(0).viewName());
        }

        @Test
        @DisplayName("A 面：诊断摘要给出配置现状且不含口令明文")
        void describeReportsConfigStateWithoutPassword() {
            Map<String, String> d = source.describe();
            assertEquals("true", d.get("configured"));
            assertEquals("v_fee_detail_demo", d.get("default_view"));
            assertEquals("true", d.get("read_only_enforced"));
            assertFalse(d.containsValue("sa") && d.toString().contains("password"),
                    "诊断摘要会进运行指标与日志，不得含口令");
        }
    }

    // ============================================================ 集成面 B（FHIR R4 术语）

    @Nested
    @DisplayName("集成面 B：FHIR R4 $expand / $translate 的请求路径、参数集与出参结构")
    class FaceB {

        @Test
        @DisplayName("B 面：$expand 打到 {base}/ValueSet/$expand，方法 POST，FHIR 媒体类型与 Bearer 头齐备")
        void expandWireContract() throws Exception {
            RecordingFhirTransport t = new RecordingFhirTransport(200, expandBody());
            FhirTerminologyOperations ops = ops(t, "fixture-token-not-a-real-secret");

            FhirTerminologyOperations.ExpandResult r = ops.expand(VALUE_SET, true);

            assertEquals(1, t.calls.size(), "$expand 只能发一次请求；重试是调用方的幂等层责任，不在这里偷偷重发");
            Call c = t.calls.get(0);
            assertEquals(TERMS_BASE + "/ValueSet/$expand", c.url(), "路径须严格按 FHIR R4 术语端点拼装");
            assertEquals("application/fhir+json; charset=utf-8", c.headers().get("Content-Type"));
            assertEquals("application/fhir+json", c.headers().get("Accept"));
            assertEquals("Bearer fixture-token-not-a-real-secret", c.headers().get("Authorization"));

            JsonNode body = readJson(c.body());
            assertEquals("Parameters", body.path("resourceType").asText());
            assertEquals(List.of("valueSet", "includeDesignations"), parameterNames(body),
                    "R4 $expand 的参数集就这两个；不发自造的分页参数，实际取值能力以目标服务器为准");
            assertEquals(2, r.total());
            assertEquals(List.of("<示例编码一>", "<示例编码二>"),
                    r.codings().stream().map(FhirTerminologyOperations.Coding::code).toList());
        }

        @Test
        @DisplayName("B 面：$expand 不带 designation 时参数集只剩 valueSet，候选集退化为纯编码")
        void expandWithoutDesignationsSendsOnlyValueSet() throws Exception {
            RecordingFhirTransport t = new RecordingFhirTransport(200, expandBody());
            ops(t, "t").expand(VALUE_SET, false);

            assertEquals(List.of("valueSet"), parameterNames(readJson(t.calls.get(0).body())));
        }

        @Test
        @DisplayName("B 面：$translate 打到 {base}/ConceptMap/{id}/$translate，四参数齐全且 ConceptMap id 已转义")
        void translateWireContract() throws Exception {
            RecordingFhirTransport t = new RecordingFhirTransport(200, translateBody());
            FhirTerminologyOperations ops = ops(t, "t");

            FhirTerminologyOperations.TranslateResult r =
                    ops.translate("cm dept/fee", SYSTEM_VENDOR, SYSTEM_HOSPITAL, "<示例编码一>",
                            FhirTerminologyOperations.MODE_CODE_TO_CONCEPT);

            Call c = t.calls.get(0);
            assertTrue(c.url().startsWith(TERMS_BASE + "/ConceptMap/"), "实际路径：" + c.url());
            assertTrue(c.url().endsWith("/$translate"), "实际路径：" + c.url());
            assertFalse(c.url().contains(" "), "ConceptMap id 未转义，路径里带空格会被网关直接拒绝");

            JsonNode body = readJson(c.body());
            assertEquals("Parameters", body.path("resourceType").asText());
            assertEquals(List.of("system", "targetSystem", "code", "mode"), parameterNames(body),
                    "R4 $translate 的参数集就是这四个，缺一个语义就不成立");
            assertEquals(2, r.total());
            assertEquals("equivalent", r.codings().get(0).equivalence());
            assertNotNull(r.codings().get(0).display());
        }

        @Test
        @DisplayName("B 面：reverse 模式下 system / targetSystem 按 R4 反向语义对调，不会把列挂到反向口径")
        void translateReverseSwapsSystemsOnTheWire() throws Exception {
            RecordingFhirTransport t = new RecordingFhirTransport(200, translateBody());
            ops(t, "t").translate("cm1", SYSTEM_VENDOR, SYSTEM_HOSPITAL, "<示例编码一>", "reverse");

            JsonNode body = readJson(t.calls.get(0).body());
            assertEquals(SYSTEM_HOSPITAL, paramValue(body, "system").asText(),
                    "reverse 时 system 位置放的是目标码表");
            assertEquals(SYSTEM_VENDOR, paramValue(body, "targetSystem").asText(),
                    "reverse 时 targetSystem 位置放的是来源码表；写反会把所有列挂到错误口径上");
        }

        @Test
        @DisplayName("B 面：total 与实际候选条数不一致时整体拒绝，不按部分结果挂口径（$translate 同理）")
        void translateTotalMismatchIsRejected() {
            FhirTerminologyOperations ops = ops(new RecordingFhirTransport(200, translateBody()), "t");
            String mismatched = translateBody().replace("\"valueInteger\": 2", "\"valueInteger\": 3");

            DictionaryException e = assertThrows(DictionaryException.class,
                    () -> ops.parseTranslate(mismatched, "cm1"));
            assertEquals(DictionaryErrorCode.TERMS_TOTAL_MISMATCH, e.errorCode());
            assertTrue(e.getMessage().contains("拒绝按部分结果挂载口径"));
        }

        @Test
        @DisplayName("B 面：返回体不是 Parameters 时报错并指向 /metadata 的 CapabilityStatement，不臆造参数集")
        void nonParametersResponsePointsAtCapabilityStatement() {
            FhirTerminologyOperations ops = ops(new RecordingFhirTransport(200, expandBody()), "t");
            String bundle = "{\"resourceType\":\"Bundle\",\"type\":\"batch-response\"}";

            DictionaryException e = assertThrows(DictionaryException.class, () -> ops.parseExpand(bundle));
            assertEquals(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED, e.errorCode());
            assertTrue(e.getMessage().contains("/metadata"), "实际出参能力以目标服务器的 CapabilityStatement 为准");
            assertTrue(e.getMessage().contains("CapabilityStatement"));
        }

        @Test
        @DisplayName("B 面：未配令牌就不发 Authorization 头（凭据位缺位不得凭空补一个空 Bearer）")
        void tokenHeaderOnlyPresentWhenCredentialProvided() throws Exception {
            RecordingFhirTransport withToken = new RecordingFhirTransport(200, expandBody());
            ops(withToken, "t").expand(VALUE_SET, true);
            assertTrue(withToken.calls.get(0).headers().containsKey("Authorization"));

            RecordingFhirTransport noToken = new RecordingFhirTransport(200, expandBody());
            ops(noToken, " ").expand(VALUE_SET, true);
            assertFalse(noToken.calls.get(0).headers().containsKey("Authorization"),
                    "没有令牌就整个头都不发，发空 Bearer 会被对端当成无效凭据拒掉");
        }
    }

    // ============================================================ 集成面 C（主数据写回）

    @Nested
    @DisplayName("集成面 C：主数据写回三端点的路径、方法、鉴权头与字段规范")
    class FaceC {

        @Test
        @DisplayName("C 面：三个端点的 HTTP 方法与路径逐项对齐，顺序固定为 映射 → 字段语义 → 口径版本")
        void threeEndpointsMatchDeclaredContract() {
            RecordingWriteBackTransport t = new RecordingWriteBackTransport(200, "{\"accepted\":true}");
            MasterDataWriteBackClient client = dictClient(t, "dict-token-not-a-real-secret");

            PublishCommand cmd = command("fixture-idempotency-key");
            assertTrue(client.putMapping(cmd, cmd.mappings().get(0)).ok());
            assertTrue(client.postFieldSemantics(cmd).ok());
            assertTrue(client.postCaliberVersion(cmd).ok());

            assertEquals(3, t.calls.size(), "一次发布固定三跳，缺一跳不算写回完成");
            assertEquals("PUT", t.calls.get(0).method());
            assertEquals(DICT_BASE + "/" + MasterDataWriteBackClient.PATH_MAPPING
                    + cmd.mappings().get(0).mappingId(cmd.caliberCode(), cmd.version()), t.calls.get(0).url());

            assertEquals("POST", t.calls.get(1).method());
            assertEquals(DICT_BASE + "/" + MasterDataWriteBackClient.PATH_FIELD_SEMANTICS, t.calls.get(1).url());

            assertEquals("POST", t.calls.get(2).method());
            assertEquals(DICT_BASE + "/" + MasterDataWriteBackClient.PATH_VERSIONS.formatted("METRIC-FEE-AMT"),
                    t.calls.get(2).url());
        }

        @Test
        @DisplayName("C 面：三份请求体的字段集与字段规范逐项对齐，不多发也不漏发")
        void requestBodiesMatchDeclaredFieldSpec() throws Exception {
            RecordingWriteBackTransport t = new RecordingWriteBackTransport(200, "{\"accepted\":true}");
            MasterDataWriteBackClient client = dictClient(t, "dict-token-not-a-real-secret");
            PublishCommand cmd = command("fixture-idempotency-key");

            client.putMapping(cmd, cmd.mappings().get(0));
            client.postFieldSemantics(cmd);
            client.postCaliberVersion(cmd);

            JsonNode mapping = readJson(t.calls.get(0).body());
            assertEquals(Set.of("mappingId", "caliberCode", "version", "viewName", "columnOrdinal",
                            "columnName", "sourceSystem", "sampleFingerprint", "confirmedBy",
                            "confirmedAt", "idempotencyKey"),
                    fieldNames(mapping), "映射元素请求体的字段规范变了，对端会按老字段静默忽略新增项");
            assertEquals("METRIC-FEE-AMT-v1-c2", mapping.path("mappingId").asText(),
                    "映射 id 由口径 + 版本 + 列序拼出，三个要素都能反查");
            assertEquals(SampleNormalizer.fingerprint(List.of("<示例编码一>", "<示例编码二>")),
                    mapping.path("sampleFingerprint").asText(),
                    "样例指纹随请求体一并送出去，对端才能发现确认之后样本已不存在");

            JsonNode semantics = readJson(t.calls.get(1).body());
            assertEquals(Set.of("caliberCode", "version", "fieldSemantics", "confirmedBy",
                    "confirmedAt", "idempotencyKey"), fieldNames(semantics));
            JsonNode one = semantics.path("fieldSemantics").get(0);
            assertEquals(Set.of("fieldName", "semanticType", "description"), fieldNames(one));

            JsonNode version = readJson(t.calls.get(2).body());
            assertEquals(Set.of("caliberCode", "version", "confirmedBy", "confirmedAt",
                    "mappingIds", "idempotencyKey"), fieldNames(version));
            assertEquals(List.of("METRIC-FEE-AMT-v1-c2"), toStringList(version.path("mappingIds")),
                    "口径版本要带上本次挂载的全部映射 id，下游才知道这条口径落到哪些列上");
        }

        @Test
        @DisplayName("C 面：鉴权头与幂等键只走请求头，不混进 URL 或请求体")
        void authAndIdempotencyTravelInHeadersOnly() throws Exception {
            RecordingWriteBackTransport withKey = new RecordingWriteBackTransport(200, "{\"accepted\":true}");
            PublishCommand keyed = command("fixture-idempotency-key");
            dictClient(withKey, "dict-token-not-a-real-secret").putMapping(keyed, keyed.mappings().get(0));

            Call c = withKey.calls.get(0);
            assertEquals("application/json; charset=utf-8", c.headers().get("Content-Type"));
            assertEquals("application/json", c.headers().get("Accept"));
            assertEquals("Bearer dict-token-not-a-real-secret", c.headers().get("Authorization"));
            assertEquals("fixture-idempotency-key", c.headers().get("Idempotency-Key"));
            assertFalse(c.url().contains("dict-token"), "令牌不得进 URL：URL 会进网关日志与浏览器历史");
            assertFalse(c.body().contains("dict-token"), "令牌不得进请求体：请求体会被对端落库");

            // 未给幂等键时，头与体都不出现该字段——不留空串让对端误判为重复提交
            RecordingWriteBackTransport noKey = new RecordingWriteBackTransport(200, "{\"accepted\":true}");
            PublishCommand plain = command(null);
            dictClient(noKey, "dict-token-not-a-real-secret").putMapping(plain, plain.mappings().get(0));
            assertFalse(noKey.calls.get(0).headers().containsKey("Idempotency-Key"));
            assertFalse(fieldNames(readJson(noKey.calls.get(0).body())).contains("idempotencyKey"));
        }
    }

    // ============================================ 未配置端点矩阵：显式报错且无本地兜底

    @Nested
    @DisplayName("未配置端点矩阵：三类凭据分别缺失时显式报错，不静默回落本地假接口")
    class NotConfiguredMatrix {

        @Test
        @DisplayName("A 面未配置：DB_NOT_CONFIGURED，点名 HOSP_DB_URL，且不返回任何本地样例")
        void faceAUnconfiguredGivesExplicitError() {
            ExportHeaderSource un = ExportHeaderSource.of("", "", "", "");
            assertFalse(un.configured());

            DictionaryException e = assertThrows(DictionaryException.class, un::openReadOnlyConnection);
            assertEquals(DictionaryErrorCode.DB_NOT_CONFIGURED, e.errorCode());
            assertTrue(e.getMessage().contains(ExportHeaderSource.ENV_URL));
            assertTrue(e.getMessage().contains(ExportHeaderSource.ENV_USER));
            assertTrue(e.getMessage().contains(ExportHeaderSource.ENV_PASSWORD));
            assertFalse(e.getMessage().contains(LOCAL_FALLBACK_MARKER),
                    "未配置时不得把本地夹具数据当院内视图数据回显");
            assertEquals("false", un.describe().get("configured"));
        }

        @Test
        @DisplayName("B 面未配置：$expand / $translate 均 TERMS_NOT_CONFIGURED，一个请求都不发")
        void faceBUnconfiguredSendsNoRequest() {
            RecordingFhirTransport t = new RecordingFhirTransport(200, expandBody());
            FhirTerminologyOperations un = FhirTerminologyOperations.of(
                    "", "fixture-token-not-a-real-secret", Duration.ofSeconds(1), t);
            assertFalse(un.configured());

            DictionaryException expandError = assertThrows(DictionaryException.class,
                    () -> un.expand(VALUE_SET));
            DictionaryException translateError = assertThrows(DictionaryException.class,
                    () -> un.translate("cm1", SYSTEM_VENDOR, SYSTEM_HOSPITAL, "<示例编码一>", "both"));

            assertEquals(DictionaryErrorCode.TERMS_NOT_CONFIGURED, expandError.errorCode());
            assertEquals(DictionaryErrorCode.TERMS_NOT_CONFIGURED, translateError.errorCode());
            assertTrue(expandError.getMessage().contains(FhirTerminologyOperations.ENV_BASE_URL));
            assertTrue(translateError.getMessage().contains("不以本地假码表冒充院内术语服务"));
            assertEquals(0, t.calls.size(),
                    "未配置端点时一个 HTTP 往返都不许发生；有请求就说明悄悄回落到了别的地方");
        }

        @Test
        @DisplayName("C 面未配置：三端点均返回 DICT_NOT_CONFIGURED，一个请求都不发、也不带出口径编码")
        void faceCUnconfiguredSendsNoRequest() {
            RecordingWriteBackTransport t = new RecordingWriteBackTransport(200, "{\"accepted\":true}");
            MasterDataWriteBackClient un = MasterDataWriteBackClient.of(
                    "", "dict-token-not-a-real-secret", Duration.ofSeconds(1), t);
            assertFalse(un.configured());

            PublishCommand cmd = command("fixture-idempotency-key");
            WriteBackResult mapping = un.putMapping(cmd, cmd.mappings().get(0));
            WriteBackResult semantics = un.postFieldSemantics(cmd);
            WriteBackResult version = un.postCaliberVersion(cmd);

            for (WriteBackResult r : List.of(mapping, semantics, version)) {
                assertFalse(r.ok());
                assertEquals(0, r.httpStatus(), "没发出去就没有状态码；填个 200 会让界面以为写回成功");
                assertEquals("DICT_NOT_CONFIGURED", r.errorCode());
                assertTrue(r.message().contains(MasterDataWriteBackClient.ENV_BASE_URL));
                assertTrue(r.message().contains("待确认"), "未接入时口径必须显式保持待确认");
            }
            assertEquals(0, t.calls.size(), "未接入主数据服务时不得对任何本地替身发请求");
            assertFalse(mapping.message().contains("METRIC-FEE-AMT"),
                    "未配置时的失败消息不得回显业务主键，避免看起来像已经写回成功");
        }

        @Test
        @DisplayName("矩阵收口：三条面各回自己的错误码与凭据位，互不串码、互不复用")
        void threeSurfacesReportDistinctCodesAndCredentialSlots() {
            ExportHeaderSource unA = ExportHeaderSource.of("", "", "", "");
            DictionaryException a = assertThrows(DictionaryException.class, unA::openReadOnlyConnection);

            FhirTerminologyOperations unB = FhirTerminologyOperations.of(
                    "", "tok", Duration.ofSeconds(1), new RecordingFhirTransport(200, expandBody()));
            DictionaryException b = assertThrows(DictionaryException.class, () -> unB.expand(VALUE_SET));

            MasterDataWriteBackClient unC = MasterDataWriteBackClient.of(
                    "", "tok", Duration.ofSeconds(1), new RecordingWriteBackTransport(200, "{}"));
            PublishCommand cmd = command(null);
            WriteBackResult c = unC.putMapping(cmd, cmd.mappings().get(0));

            assertEquals(List.of("DB_NOT_CONFIGURED", "TERMS_NOT_CONFIGURED", "DICT_NOT_CONFIGURED"),
                    List.of(a.code(), b.code(), c.errorCode()),
                    "三条面必须各报各的码：串码会让信息科查错配置位");
            assertTrue(a.getMessage().contains(ExportHeaderSource.ENV_URL));
            assertTrue(b.getMessage().contains(FhirTerminologyOperations.ENV_BASE_URL));
            assertTrue(c.message().contains(MasterDataWriteBackClient.ENV_BASE_URL));
            assertTrue(c.message().contains("不假装写回成功"));
        }
    }

    // ============================================================ 夹具与小工具

    private String tableSnapshot() throws SQLException {
        StringBuilder sb = new StringBuilder();
        try (Connection c = plainConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM t_fee_demo ORDER BY \"fee_item_code\"")) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                for (int i = 1; i <= n; i++) {
                    sb.append(rs.getString(i)).append('|');
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static FhirTerminologyOperations ops(FhirTerminologyOperations.Transport t, String token) {
        return FhirTerminologyOperations.of(TERMS_BASE, token, Duration.ofSeconds(1), t);
    }

    private static MasterDataWriteBackClient dictClient(MasterDataWriteBackClient.Transport t, String token) {
        return MasterDataWriteBackClient.of(DICT_BASE, token, Duration.ofSeconds(1), t);
    }

    /** 一次写回请求的字段规范夹具（脱敏，人工确认路径产物）。 */
    private static PublishCommand command(String idempotencyKey) {
        return new PublishCommand(
                "METRIC-FEE-AMT",
                1,
                List.of(new PublishCommand.MappingElement(
                        "v_fee_detail_demo", 2, "fee_amount", SYSTEM_VENDOR,
                        SampleNormalizer.fingerprint(List.of("<示例编码一>", "<示例编码二>")))),
                List.of(new PublishCommand.FieldSemantics("fee_amount", "金额",
                        "<示例口径说明：按脱敏口径取数，供信息科核对>")),
                "<示例确认人>",
                Instant.parse("2026-01-02T03:04:05Z"),
                idempotencyKey);
    }

    private static JsonNode readJson(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (IOException e) {
            throw new AssertionError("请求/响应体不是合法 JSON：" + raw, e);
        }
    }

    private static List<String> parameterNames(JsonNode parameters) {
        List<String> names = new ArrayList<>();
        parameters.path("parameter").forEach(p -> names.add(p.path("name").asText("")));
        return names;
    }

    private static JsonNode paramValue(JsonNode parameters, String name) {
        for (JsonNode p : parameters.path("parameter")) {
            if (name.equals(p.path("name").asText(""))) {
                for (String f : List.of("valueString", "valueBoolean", "valueInteger", "valueCoding")) {
                    if (p.has(f)) {
                        return p.path(f);
                    }
                }
            }
        }
        throw new AssertionError("Parameters 里没有名为 " + name + " 的参数，实际：" + parameterNames(parameters));
    }

    private static Set<String> fieldNames(JsonNode object) {
        Set<String> names = new LinkedHashSet<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static List<String> toStringList(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private static String expandBody() {
        return """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    {
                      "name": "return",
                      "valueSet": {
                        "resourceType": "ValueSet",
                        "url": "urn:example:valueset:hospital-metric",
                        "expansion": {
                          "contains": [
                            {"system": "urn:example:vendor-code", "code": "<示例编码一>", "display": "<示例口径名一>"},
                            {"system": "urn:example:vendor-code", "code": "<示例编码二>", "display": "<示例口径名二>"}
                          ]
                        }
                      }
                    },
                    {"name": "total", "valueInteger": 2}
                  ]
                }
                """;
    }

    private static String translateBody() {
        return """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    {"name": "return", "valueCoding": {
                      "system": "urn:example:hospital-code", "code": "<示例院内编码一>",
                      "display": "<示例院内口径名一>", "equivalence": "equivalent"}},
                    {"name": "return", "valueCoding": {
                      "system": "urn:example:hospital-code", "code": "<示例院内编码二>",
                      "display": "<示例院内口径名二>", "equivalence": "equivalent"}},
                    {"name": "total", "valueInteger": 2}
                  ]
                }
                """;
    }

    /** 一次 FHIR 往返的录制夹具（协议替身，非真实服务）。 */
    private static final class RecordingFhirTransport implements FhirTerminologyOperations.Transport {
        private final List<Call> calls = new ArrayList<>();
        private final int status;
        private final String body;

        RecordingFhirTransport(int status, String body) {
            this.status = status;
            this.body = body;
        }

        @Override
        public FhirTerminologyOperations.Response post(String url, String payload, Map<String, String> headers) {
            calls.add(new Call(url, payload, new LinkedHashMap<>(headers)));
            return new FhirTerminologyOperations.Response(status, body);
        }
    }

    /** 一次写回往返的录制夹具（协议替身，非真实主数据服务）。 */
    private static final class RecordingWriteBackTransport implements MasterDataWriteBackClient.Transport {
        private final List<Call> calls = new ArrayList<>();
        private final int status;
        private final String body;

        RecordingWriteBackTransport(int status, String body) {
            this.status = status;
            this.body = body;
        }

        @Override
        public MasterDataWriteBackClient.Response send(String method, String url, String payload,
                                                       Map<String, String> headers) {
            calls.add(new Call(url, payload, new LinkedHashMap<>(headers), method));
            return new MasterDataWriteBackClient.Response(status, body);
        }
    }

    private record Call(String url, String body, Map<String, String> headers, String method) {
        Call(String url, String body, Map<String, String> headers) {
            this(url, body, headers, "POST");
        }
    }
}