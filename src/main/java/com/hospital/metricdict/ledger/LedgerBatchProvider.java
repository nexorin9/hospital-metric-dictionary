package com.hospital.metricdict.ledger;

import java.util.Optional;

/**
 * 取某一视图本轮的口径对照表批次。
 *
 * <p>与 {@link com.hospital.metricdict.web.MatchReportProvider} /
 * {@link com.hospital.metricdict.web.UnmappedListProvider} 是同一个约定：
 * 查不到就返回 {@link Optional#empty()}，<b>不返回空批次</b>。
 * 空批次意味着「这个视图一列都没有」或「这一列都挂上了」，
 * 与「还没产出」完全是两回事；混起来会让科室拿着一张空表去交差。
 */
@FunctionalInterface
public interface LedgerBatchProvider {

    /** 按视图名取本轮可导出的对照表批次；尚未产出则为空。 */
    Optional<LedgerBatch> findByView(String viewName);

    /** 永远返回空的默认实现：页面据此显示「本批未产出」，而不是给一张空表。 */
    LedgerBatchProvider EMPTY = viewName -> Optional.empty();
}
