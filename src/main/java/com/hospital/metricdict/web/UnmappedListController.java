package com.hospital.metricdict.web;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.unmapped.NoFallbackGuard;
import com.hospital.metricdict.unmapped.UnmappedList;
import com.hospital.metricdict.unmapped.UnmappedListExporter;
import com.hospital.metricdict.unmapped.UnmappedListViewBlock;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * 「挂不上的列」清单的独立页面与导出端点。
 *
 * <p>为什么单独一页而不是塞进口径对照表主屏：两片的性质相反——对照表每一行都是
 * 院内已认可的映射，可以直接拿去对账；清单每一行都还没结论。混在一页里，
 * 导出时谁也分不清哪几行能直接用。因此这里给独立 URL 与独立文件名，
 * 下载得到的文件自带标题行，落到 Excel 里仍然认得出是哪一片。
 *
 * <p>页面与导出都只读，不推进任何口径状态；导出前统一跑一次
 * {@link NoFallbackGuard#assertListCarriesNoTargetCode}，确保导出件里
 * 不会出现带目标口径的清单行。
 */
@Controller
@RequestMapping("/unmapped")
public class UnmappedListController {

    private final UnmappedListProvider provider;

    public UnmappedListController(UnmappedListProvider provider) {
        this.provider = provider == null ? UnmappedListProvider.EMPTY : provider;
    }

    /** 清单页面。未产出清单时显示「未产出」，不谎称「全部挂上了」。 */
    @GetMapping
    public String page(@RequestParam(value = "view", required = false) String view, Model model) {
        model.addAttribute("view", view == null ? "" : view);
        Optional<UnmappedList> found = lookup(view);
        if (found.isEmpty()) {
            model.addAttribute("produced", false);
            return "unmapped";
        }
        UnmappedList list = found.get();
        NoFallbackGuard.assertListCarriesNoTargetCode(list);
        model.addAttribute("produced", true);
        model.addAttribute("block", UnmappedListViewBlock.of(list));
        return "unmapped";
    }

    /** 清单导出：CSV（UTF-8 BOM），文件名与口径对照表不同。 */
    @GetMapping("/export.csv")
    public ResponseEntity<byte[]> export(@RequestParam("view") String view) {
        if (view == null || view.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "导出挂不上列清单须指明视图名");
        }
        UnmappedList list = lookup(view).orElseThrow(() -> new DictionaryException(
                DictionaryErrorCode.COLUMN_NOT_FOUND, "视图 '%s' 本轮未产出挂不上列清单", view));
        NoFallbackGuard.assertListCarriesNoTargetCode(list);
        byte[] body = UnmappedListExporter.exportForDownload(list).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + UnmappedListExporter.suggestFileName(list) + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(body);
    }

    private Optional<UnmappedList> lookup(String view) {
        if (view == null || view.isBlank()) {
            return Optional.empty();
        }
        return provider.findByView(view);
    }
}