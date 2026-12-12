package com.hospital.metricdict.mapping;

import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.model.ModelFailureKind;

import java.util.List;

/**
 * 一列的映射草稿。这是「确定性优先、模型辅助」这条链路上唯一交出去的中间产物，
 * 它有三条性质写在类型里而不是写在文档里：
 *
 * <ol>
 *   <li><b>草稿永远落在 待确认</b>。{@link #proposalStatus()} 无条件返回
 *       {@link CaliberStatus#PENDING_CONFIRM}，不给调用方留「顺手改成 已发布」的口子。
 *       状态只能由人工确认动作经状态机推进；</li>
 *   <li><b>needs-review 是草稿自己带的</b>，不是调用方事后补的注释。
 *       模型不可达时草稿仍会给出一个确定性建议，但必须同时标 needs-review，
 *       让人在复核时知道这个建议是在模型缺席的情况下得出的；</li>
 *   <li><b>降级来源可追</b>。{@link #degradedFrom} 记的是具体失败类别，
 *       信息科据此决定去查网络还是查凭据。</li>
 * </ol>
 */
public record MappingDraft(
        ExportColumn column,
        List<MatchCandidate> candidates,
        MatchCandidate best,
        MatchPath path,
        boolean needsReview,
        ModelFailureKind degradedFrom,
        String reviewNote) {

    public MappingDraft {
        if (column == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "映射草稿缺少来源列，无法定位三元组");
        }
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        if (path == null && best != null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "映射草稿 '%s' 有建议口径却没写命中路径，复核人无从判断这是精确命中还是模型排序",
                    column.triple());
        }
        if (path != null && best == null) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "映射草稿 '%s' 没有建议口径却带了命中路径 %s，未命中不该带路径标记",
                    column.triple(), path.zh());
        }
        reviewNote = reviewNote == null ? "" : reviewNote;
        if (needsReview && degradedFrom == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "草稿 '%s' 标了 needs-review 但没写降级来源，复核人无从判断该去查什么",
                    column.triple());
        }
        if (!needsReview && degradedFrom != null) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "草稿 '%s' 未标 needs-review 却带了降级来源 %s，两处状态必须一致",
                    column.triple(), degradedFrom.name());
        }
    }

    /**
     * 草稿的提案状态。硬编码为 待确认——
     * 无论这列是精确命中、模型排序还是降级后的确定性建议，都不许自己往前走一步。
     */
    public CaliberStatus proposalStatus() {
        return CaliberStatus.PENDING_CONFIRM;
    }

    public boolean mapped() {
        return best != null;
    }

    public String triple() {
        return column.triple();
    }

    /** 草稿上直接能挂的口径编码；没命中返回空串（不返回 null）。 */
    public String caliberCode() {
        return best == null ? "" : best.caliberCode();
    }

    /** 是否走的是确定性路径（模型缺席或模型不可达时为真）。 */
    public boolean deterministicOnly() {
        return path == null || path != MatchPath.MODEL;
    }

    /** 复核面板上的一行说明。 */
    public String summary() {
        String head = "%s → %s（%s，置信度 %.2f）".formatted(
                triple(),
                best == null ? "未命中" : best.caliberName(),
                path == null ? "未命中" : path.zh(),
                best == null ? 0.0 : best.confidence());
        if (!needsReview) {
            return head;
        }
        return head + "；需人工复核：模型%s，本列退回确定性路径给出".formatted(degradedFrom.zh());
    }
}