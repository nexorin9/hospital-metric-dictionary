package com.hospital.metricdict.expand;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 主干端到端用例：一条表达式 → 一份可直接核对的候选清单文件。
 *
 * <p>用 {@code src/main/resources/sample-data} 下的脱敏样例口径与规则文件，
 * 断言候选集规模、每条候选都带口径说明与生效期间、被规则挡下的条目给出原因。
 */
class ExpandRunMainTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ExpandRunMain.Cli cli(String expression, Path out, String extension) {
        return new ExpandRunMain.Cli(expression, null, ExpandRunMain.SAMPLE_RULES,
                extension, out.toString(), true, "", "", "");
    }

    private static JsonNode readDoc(Path out) throws IOException {
        assertTrue(Files.exists(out), "候选清单应已落盘：" + out);
        return MAPPER.readTree(Files.readString(out, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("主干：住院层级展开出候选清单，每条都带口径说明与生效期间")
    void mainPathProducesCandidateLedger(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("candidates.json");

        int exit = ExpandRunMain.run(cli("level: LV-INPATIENT", out, "linecheck"));

        assertEquals(0, exit, "有候选时应以 0 退出");
        JsonNode doc = readDoc(out);
        assertFalse(doc.get("blocked").asBoolean());
        assertEquals("并列选项形式", doc.get("parsed_form").asText());
        assertEquals("LV-INPATIENT", doc.get("facets").get("level").asText());
        assertEquals("linecheck", doc.get("rule").get("extension").asText());
        assertEquals(40, doc.get("rule").get("fingerprint").asText().length(), "规则指纹应为 40 位 SHA-1");

        JsonNode candidates = doc.get("candidates");
        assertTrue(candidates.size() >= 2, "候选集至少 2 条，实际 " + candidates.size());
        assertEquals(candidates.size(), doc.get("candidate_count").asInt());
        for (JsonNode c : candidates) {
            assertFalse(c.get("caliber_text").asText().isBlank(), "候选须带口径说明：" + c.get("caliber_code"));
            assertTrue(c.hasNonNull("effective_from"), "候选须带生效起日：" + c.get("caliber_code"));
            assertTrue(c.has("effective_to"), "候选须带生效止日字段（无则为空）：" + c.get("caliber_code"));
        }
        ListAssert.assertContains(candidates, "LV-INPATIENT");
        ListAssert.assertContains(candidates, "MT-IN-BED-001");
    }

    @Test
    @DisplayName("未通过发布前校验的口径被挡下并写明原因，不混入候选集")
    void ruleViolationsAreReportedNotSilentlyDropped(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("candidates.json");

        ExpandRunMain.run(cli("level: LV-INPATIENT", out, "linecheck"));
        JsonNode doc = readDoc(out);

        JsonNode rejected = doc.get("rejected");
        assertTrue(rejected.has("MT-IN-DIS-002 v1"), "说明为「待定」的口径应被规则挡下：" + rejected);
        assertTrue(rejected.get("MT-IN-DIS-002 v1").toString().contains("待定"),
                "拒绝原因须引用违规内容：" + rejected.get("MT-IN-DIS-002 v1"));
        for (JsonNode c : doc.get("candidates")) {
            assertFalse("MT-IN-DIS-002".equals(c.get("caliber_code").asText()), "被挡下的口径不得出现在候选集");
        }
    }

    @Test
    @DisplayName("时间窗与排除条件在主路径上同样生效")
    void windowAndExclusionApplyOnMainPath(@TempDir Path dir) throws IOException {
        Path out = dir.resolve("candidates.json");

        int exit = ExpandRunMain.run(cli(
                "level: LV-OUTPATIENT, window: 2024-01-01/2024-12-31, exclude: \"门诊处方数\"", out, "linecheck"));

        JsonNode doc = readDoc(out);
        assertTrue(doc.get("rejected").has("MT-OUT-RX-001 v1"), "排除条件命中的条目应被挡下");
        assertFalse(doc.get("rejected").get("MT-OUT-RX-001 v1").toString().contains("生效期间"),
                "排除原因应是排除条件本身：" + doc.get("rejected").get("MT-OUT-RX-001 v1"));
        assertTrue(doc.get("rejected").has("MT-OUT-DIAG-001 v2"),
                "生效期在窗口之后的版本应被挡下：" + doc.get("rejected"));
        assertEquals(0, doc.get("candidate_count").asInt() > 0 ? exit : 4);
    }

    @Test
    @DisplayName("规则引擎缺失：显式失败，不把整本字典当成候选集放行")
    void missingEngineBlocks(@TempDir Path dir) {
        Path out = dir.resolve("candidates.json");

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> ExpandRunMain.run(cli("level: LV-INPATIENT", out, "derive")));

        assertEquals(DictionaryErrorCode.MISSING_ENGINE, e.errorCode());
        assertTrue(e.getMessage().contains("Missing script engine 'derive'."));
        assertFalse(Files.exists(out), "阻断时不应落一份看起来正常的候选清单");
    }

    @Test
    @DisplayName("规则语法非法：报错带文件名与行号，同样阻断")
    void brokenRulesBlock(@TempDir Path dir) throws IOException {
        Path rules = dir.resolve("broken.rules.linecheck");
        Files.writeString(rules, "REQUIRE caliber_code NOT_BLANK\nWISHH caliber_text NOT_BLANK\n",
                StandardCharsets.UTF_8);
        ExpandRunMain.Cli cli = new ExpandRunMain.Cli("level: LV-INPATIENT", rules.toString(),
                "broken.rules.linecheck", "linecheck", dir.resolve("candidates.json").toString(),
                true, "", "", "");

        DictionaryException e = assertThrows(DictionaryException.class, () -> ExpandRunMain.run(cli));

        assertEquals(DictionaryErrorCode.RULE_SYNTAX_ERROR, e.errorCode());
        assertTrue(e.getMessage().contains("broken.rules.linecheck"), "实际：" + e.getMessage());
        assertTrue(e.getMessage().contains("第 2 行"), "实际：" + e.getMessage());
    }

    /** 只做「候选编码是否出现」的断言，避免把断言细节塞进主用例里。 */
    private static final class ListAssert {
        static void assertContains(JsonNode candidates, String caliberCode) {
            boolean found = false;
            for (JsonNode c : candidates) {
                if (caliberCode.equals(c.get("caliber_code").asText())) {
                    found = true;
                    break;
                }
            }
            assertTrue(found, "候选集应包含 " + caliberCode + "，实际：" + candidates);
        }
    }
}