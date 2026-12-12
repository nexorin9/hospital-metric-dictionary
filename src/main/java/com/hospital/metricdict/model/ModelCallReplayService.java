package com.hospital.metricdict.model;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.prompt.PromptTemplateDiff;
import com.hospital.metricdict.prompt.PromptTemplateRegistry;

import java.util.List;

/**
 * 调用链回放服务。三个入口对应三类真实提问：
 *
 * <ul>
 *   <li>{@link #byCaliberCode} —— 医保办问「{@code JZ-014} 这个口径到底被哪几列判过去、
 *       哪几次调模型给的」；</li>
 *   <li>{@link #byMappingId} —— 病案/信息科问「这张报表的这一列，前后几次挂的口径怎么变的、
 *       提示词是不是也换过版」；</li>
 *   <li>{@link #byTemplate} —— 改完提示词想复盘「这一版上线之后跑挂过多少次」。</li>
 * </ul>
 *
 * <p><b>查不到就明说查不到。</b>三个入口都不返回空回放：{@code REPLAY_NOT_FOUND}
 * 报的是「这个口径 / 这一列在本轮审计里压根没有模型调用记录」，
 * 而不是给一个空列表让调用方自己猜。空列表在界面上长得和「查错了」一样，
 * 这是审计工具最容易出的错。
 */
public final class ModelCallReplayService {

    private final ModelCallAuditRepository audits;
    private final PromptTemplateRegistry templates;   // 可为 null：只回放不出差异

    public ModelCallReplayService(ModelCallAuditRepository audits) {
        this(audits, null);
    }

    public ModelCallReplayService(ModelCallAuditRepository audits, PromptTemplateRegistry templates) {
        if (audits == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "调用链回放缺少模型调用审计表：没有留痕就没有可回放的调用链");
        }
        this.audits = audits;
        this.templates = templates;
    }

    /** 按口径编码回放。空结果报 {@code REPLAY_NOT_FOUND}。 */
    public ModelCallReplay byCaliberCode(String caliberCode) {
        requireKey(caliberCode, "口径编码");
        return build(ModelCallReplay.QueryKind.BY_CALIBER_CODE, caliberCode,
                audits.listByCaliberCode(caliberCode));
    }

    /** 按映射 id（视图#序号#列名）回放。空结果报 {@code REPLAY_NOT_FOUND}。 */
    public ModelCallReplay byMappingId(String mappingId) {
        requireKey(mappingId, "映射 id");
        return build(ModelCallReplay.QueryKind.BY_MAPPING_ID, mappingId,
                audits.listByMappingId(mappingId));
    }

    /** 按提示模板版本回放。空结果报 {@code REPLAY_NOT_FOUND}。 */
    public ModelCallReplay byTemplate(String templateId, int version) {
        if (templateId == null || templateId.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "按提示模板回放时缺少模板 id");
        }
        if (version <= 0) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示模板 '%s' 的回放版本号 %d 非法：版本 0 只是未挂模板的占位，不是可回放的版本",
                    templateId, version);
        }
        return build(ModelCallReplay.QueryKind.BY_TEMPLATE, templateId + "/v" + version,
                audits.listByTemplate(templateId, version));
    }

    /**
     * 把一条回放链上跑过的提示版本按时间顺序整理出来，供「改版能不能解释这次差异」这一步。
     * 链上只出现过一版就直接说只有一版——不存在「取前后两版做 diff」这种凑合。
     */
    public String explainTemplateDrift(ModelCallReplay replay) {
        if (replay == null || replay.size() == 0) {
            throw new DictionaryException(DictionaryErrorCode.REPLAY_NOT_FOUND,
                    "回放链为空，无从解释提示改版是否影响了结果");
        }
        if (templates == null) {
            throw new DictionaryException(DictionaryErrorCode.PROMPT_TEMPLATE_NOT_PERSISTED,
                    "未接提示模板版本表，只能报版本号差异，给不出逐行差异视图");
        }
        List<com.hospital.metricdict.prompt.PromptTemplateRef> refs =
                replay.steps().stream().map(ModelCallReplay.Step::template)
                        .filter(com.hospital.metricdict.prompt.PromptTemplateRef::present)
                        .distinct()
                        .toList();
        if (refs.size() <= 1) {
            return "该调用链始终使用 %s，未换版；差异不能归因于提示改版".formatted(
                    refs.isEmpty() ? "未挂模板" : refs.get(0).summary());
        }
        PromptTemplateDiff d = templates.diff(refs.get(0).templateId(),
                refs.get(0).version(), refs.get(refs.size() - 1).version());
        return "该调用链先后使用 %s；差异视图：\n%s".formatted(
                String.join(" → ", refs.stream()
                        .map(com.hospital.metricdict.prompt.PromptTemplateRef::summary).toList()),
                d.render());
    }

    private ModelCallReplay build(ModelCallReplay.QueryKind kind, String key, List<ModelCallAudit> rows) {
        if (rows == null || rows.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.REPLAY_NOT_FOUND,
                    "%s '%s' 在本轮模型调用审计里没有任何记录，无可回放；"
                            + "请确认该对象本轮确实走过模型路径（未挂口径的列不会产生模型调用）",
                    kind.zh(), key);
        }
        return ModelCallReplay.of(kind, key, rows);
    }

    private static void requireKey(String key, String what) {
        if (key == null || key.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "调用链回放缺少%s，无法定位要回放的调用", what);
        }
    }
}