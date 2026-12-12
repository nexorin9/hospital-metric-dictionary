package com.hospital.metricdict.web;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.ledger.LedgerBatch;
import com.hospital.metricdict.ledger.LedgerBatchProvider;
import com.hospital.metricdict.ledger.LedgerColumnSpec;
import com.hospital.metricdict.ledger.LedgerExporter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Optional;

/**
 * 口径对照表的导出页与导出端点。
 *
 * <p>页面做两件事：把两片分开展示（对照表本体在上、挂不上的列附片在下，标题与表头都不同），
 * 以及给每一列配一句白话说明——说明取自 {@link LedgerColumnSpec}，与导出件的表头同源，
 * 不会出现「页面解释了、文件里没写」。
 *
 * <p>导出的内容是<b>只读快照</b>，不推进任何口径状态：导出一次不会把提案变成已发布，
 * 也不会把没确认的行写成已确认。未产出批次时页面与端点都明说「本批未产出」，
 * 不给一张空表让人误以为对账已完成。
 */
@Controller
@RequestMapping("/ledger")
public class LedgerPageController {

    private final LedgerBatchProvider provider;

    public LedgerPageController(LedgerBatchProvider provider) {
        this.provider = provider == null ? LedgerBatchProvider.EMPTY : provider;
    }

    /** 导出页。未产出批次时显示「未产出」，不谎称「全部挂上了」。 */
    @GetMapping
    public String page(@RequestParam(value = "view", required = false) String view, Model model) {
        model.addAttribute("view", view == null ? "" : view);
        model.addAttribute("mappedColumns", LedgerColumnSpec.MAPPED_COLUMNS);
        model.addAttribute("unmappedColumns", LedgerColumnSpec.UNMAPPED_COLUMNS);
        Optional<LedgerBatch> found = lookup(view);
        if (found.isEmpty()) {
            model.addAttribute("produced", false);
            return "ledger";
        }
        LedgerBatch batch = found.get();
        model.addAttribute("produced", true);
        model.addAttribute("batch", batch);
        model.addAttribute("fileName", LedgerExporter.suggestFileName(batch));
        return "ledger";
    }

    /** 导出 CSV（UTF-8 BOM）。同批次重复导出内容逐字节一致，文件名也不带导出时刻。 */
    @GetMapping("/export.csv")
    public ResponseEntity<byte[]> export(@RequestParam("view") String view) {
        if (view == null || view.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "导出口径对照表须指明视图名");
        }
        LedgerBatch batch = lookup(view).orElseThrow(() -> new DictionaryException(
                DictionaryErrorCode.COLUMN_NOT_FOUND, "视图 '%s' 本轮未产出挂载结果，无对照表可导出", view));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + LedgerExporter.suggestFileName(batch) + "\"")
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .body(LedgerExporter.exportForDownload(batch));
    }

    private Optional<LedgerBatch> lookup(String view) {
        if (view == null || view.isBlank()) {
            return Optional.empty();
        }
        return provider.findByView(view);
    }
}
