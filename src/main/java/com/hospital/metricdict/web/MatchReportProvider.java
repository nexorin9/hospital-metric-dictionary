package com.hospital.metricdict.web;

import com.hospital.metricdict.mapping.MatchReport;

import java.util.Optional;

/**
 * 主屏右侧「本批列挂载结果」的取数接口：按视图名给出本批挂载结果。
 *
 * <p>与 {@link UnmappedListProvider} 是同一个约定：查不到就返回 {@link Optional#empty()}，
 * <b>不返回空报告</b>——空报告意味着「这一批每列都挂上了」，与「没跑过」是两回事。
 * 主屏据此显示「本批未产出挂载结果」，而不是把一张空表当结论。
 *
 * <p>做成接口而不是直接 new 一个匹配服务，是因为这一批结果由哪条运行主路径产出
 * （JDBC 只读表头扫描 / 手工贴表头）在本轮尚未收口；主屏只依赖本接口，
 * 换产出路径时模板不用改。
 */
@FunctionalInterface
public interface MatchReportProvider {

    /** 按视图名取本批挂载结果；没有产出过则为空。 */
    Optional<MatchReport> findByView(String viewName);

    /** 永远返回空的默认实现：本轮尚未接产出路径时主屏显示「未产出」而非「全部挂上」。 */
    MatchReportProvider EMPTY = viewName -> Optional.empty();
}
