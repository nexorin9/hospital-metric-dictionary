package com.hospital.metricdict.ledger;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.UnmappedReason;
import com.hospital.metricdict.unmapped.MatchFailureCode;
import com.hospital.metricdict.web.LedgerPageController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.ViewResolver;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 导出页与导出端点的用例：界面能打开、字段有白话解释、下载得到的字节与直接导出的一致、
 * 没产出或参数缺失时给出的是错误而不是一张空表。
 */
class LedgerExportEndpointTest {

    private static final String VIEW = "v_stat_outpatient";
    private static final String BATCH_NO = "BATCH-A1";

    private final LedgerBatch batch = sampleBatch();

    private MockMvc mvc(LedgerBatchProvider provider) {
        // 只把「控制器返回了哪个视图名」记下来：本次用例盯的是导出端点与字段说明，
        // 不是 Thymeleaf 模板渲染（那部分由页面自带的其他用例覆盖）。
        ViewResolver recording = new ViewResolver() {
            @Override
            public View resolveViewName(String viewName, Locale locale) {
                return new View() {
                    @Override
                    public String getContentType() {
                        return "text/plain;charset=UTF-8";
                    }

                    @Override
                    public void render(Map<String, ?> model, HttpServletRequest request,
                                       HttpServletResponse response) throws java.io.IOException {
                        response.setContentType(getContentType());
                        response.getWriter().write("VIEW=" + viewName);
                    }
                };
            }
        };
        return MockMvcBuilders.standaloneSetup(new LedgerPageController(provider))
                .setViewResolvers(recording)
                .build();
    }

    @Test
    @DisplayName("导出页把两片的列名与白话含义都摊开，字段说明与导出件用的是同一份规范")
    void pageExposesFieldDescriptions() throws Exception {
        MvcResult result = mvc(view -> view.equals(VIEW) ? java.util.Optional.of(batch) : java.util.Optional.empty())
                .perform(get("/ledger").param("view", VIEW))
                .andExpect(status().isOk())
                .andExpect(content().string("VIEW=ledger"))
                .andExpect(model().attribute("produced", true))
                .andExpect(model().attributeExists("mappedColumns", "unmappedColumns", "fileName"))
                .andReturn();

        @SuppressWarnings("unchecked")
        java.util.List<LedgerColumnSpec> mapped =
                (java.util.List<LedgerColumnSpec>) result.getModelAndView().getModel().get("mappedColumns");
        @SuppressWarnings("unchecked")
        java.util.List<LedgerColumnSpec> unmapped =
                (java.util.List<LedgerColumnSpec>) result.getModelAndView().getModel().get("unmappedColumns");

        assertEquals(LedgerColumnSpec.MAPPED_COLUMNS, mapped, "页面与导出件须共用同一份列规范");
        assertEquals(LedgerColumnSpec.UNMAPPED_COLUMNS, unmapped);
        for (LedgerColumnSpec spec : mapped) {
            assertFalse(spec.meaning().isBlank(), "列 " + spec.header() + " 缺一句白话含义");
            assertFalse(spec.meaning().contains("MatchReport"), "字段说明不写内部方法名：" + spec.meaning());
        }
        assertTrue(unmapped.stream().anyMatch(s -> s.header().equals("处置状态")),
                "挂不上的那几列也得有处置状态这一列");
    }

    @Test
    @DisplayName("页面把「本批未产出」说清楚，不给一张空表冒充挂全了")
    void pageSaysNotProducedWhenNoBatch() throws Exception {
        mvc(LedgerBatchProvider.EMPTY)
                .perform(get("/ledger").param("view", VIEW))
                .andExpect(status().isOk())
                .andExpect(content().string("VIEW=ledger"))
                .andExpect(model().attribute("produced", false))
                .andExpect(model().attributeDoesNotExist("batch"));
    }

    @Test
    @DisplayName("下载到的字节与直接导出逐字节一致，文件名不含导出时刻")
    void downloadMatchesDirectExport() throws Exception {
        MockHttpServletResponse response = mvc(view -> java.util.Optional.of(batch))
                .perform(get("/ledger/export.csv").param("view", VIEW))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/csv"))
                .andReturn().getResponse();

        String disposition = response.getHeader("Content-Disposition");
        assertTrue(disposition.contains(LedgerExporter.suggestFileName(batch)), "下载文件名须由批次推出：" + disposition);
        assertFalse(LedgerExporter.suggestFileName(batch).contains(":"), "文件名不带导出时刻");

        byte[] body = response.getContentAsByteArray();
        assertArrayEquals(LedgerExporter.exportForDownload(batch), body, "端点下载与直接导出须逐字节一致");
        assertArrayEquals(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                java.util.Arrays.copyOf(body, 3), "下载件须带 UTF-8 BOM");
    }

    @Test
    @DisplayName("同批次连着下载两次，拿到的是同一份内容")
    void repeatedDownloadIsStable() throws Exception {
        MockMvc mock = mvc(view -> java.util.Optional.of(batch));
        byte[] first = mock.perform(get("/ledger/export.csv").param("view", VIEW))
                .andReturn().getResponse().getContentAsByteArray();
        byte[] second = mock.perform(get("/ledger/export.csv").param("view", VIEW))
                .andReturn().getResponse().getContentAsByteArray();
        assertArrayEquals(first, second, "重复导出不产生互相矛盾的两份内容");
    }

    @Test
    @DisplayName("没产出或没指明视图时报错，不返回一张空对照表")
    void errorsInsteadOfEmptySheet() {
        DictionaryException noBatch = assertThrows(DictionaryException.class,
                () -> new LedgerPageController(LedgerBatchProvider.EMPTY).export(VIEW));
        assertEquals(DictionaryErrorCode.COLUMN_NOT_FOUND, noBatch.errorCode());

        DictionaryException blank = assertThrows(DictionaryException.class,
                () -> new LedgerPageController(LedgerBatchProvider.EMPTY).export(" "));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, blank.errorCode());
        assertInstanceOf(String.class, blank.getMessage());
    }

    @Test
    @DisplayName("控制器不接受空的批次提供者，也不会因此把页面搞崩")
    void nullProviderIsTolerated() throws Exception {
        mvc(null).perform(get("/ledger").param("view", VIEW))
                .andExpect(status().isOk())
                .andExpect(model().attribute("produced", false));
    }

    // ---------- 夹具 ----------

    private static LedgerBatch sampleBatch() {
        LedgerRow mapped = new LedgerRow("CAL-FEE-0042", "退费金额", "口径原文：按挂号流水冲正登记的退费金额合计。",
                LocalDate.of(2024, 1, 1), null, VIEW, 2, "退费金额", "fp-2",
                0.96, "统计科·张科长", java.time.Instant.parse("2026-03-11T03:00:00Z"), "已发布");
        UnmappedLedgerRow pending = UnmappedLedgerRow.pendingDisposition(
                VIEW, 9, "科室临时备注", MatchFailureCode.NO_CANDIDATE, UnmappedReason.NO_HIT, "", 0.0);
        return new LedgerBatch(VIEW + "@" + BATCH_NO, VIEW, BATCH_NO,
                List.of(mapped), List.of(pending), 2, 0.55);
    }

    }