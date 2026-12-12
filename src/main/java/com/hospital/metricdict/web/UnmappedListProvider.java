package com.hospital.metricdict.web;

import com.hospital.metricdict.unmapped.UnmappedList;

import java.util.Optional;

/**
 * 「挂不上的列」清单的取数接口：按视图名给出本轮清单。
 *
 * <p>做成接口而不是直接 new 一个服务，是因为这块清单由哪条运行主路径产出
 * （JDBC 只读表头扫描 / 手工贴表头）在本轮尚未收口；界面与导出端点只依赖本接口，
 * 换一条产出路径时页面与导出件不用改。
 *
 * <p>约定：查不到的视图返回 {@link Optional#empty()}，**不返回空清单**——
 * 空清单意味着「这一列都挂上了」，与「没跑过」是两回事。
 */
public interface UnmappedListProvider {

    /** 按视图名取本轮挂不上列清单；没有产出过则为空。 */
    Optional<UnmappedList> findByView(String viewName);

    /** 永远返回空的默认实现：本轮尚未接产出路径时页面显示「未产出清单」而非「全部挂上」。 */
    UnmappedListProvider EMPTY = viewName -> Optional.empty();
}