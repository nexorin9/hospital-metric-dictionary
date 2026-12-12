package com.hospital.metricdict.unmapped;

/**
 * 挂不上列的三种处置去向。
 *
 * <p>为什么恰好是三种：清单交给科室之后只有三类活——这列其实是我们没登记的别名
 * （补别名）、这列真的是个新指标（新建口径）、这列在本视图里本来就无意义（标记不适用）。
 * 再加第四类（比如「先挂着以后再说」）就等于把兜底又请回来了。
 */
public enum DispositionKind {

    /** 补一条别名挂到既有口径上。 */
    ADD_ALIAS("补充别名"),
    /** 该列确实是一个新指标，走新建口径流程。 */
    CREATE_CALIBER("新建口径"),
    /** 本视图内此列无口径意义（如导出表里的备注列、序号列）。 */
    MARK_NOT_APPLICABLE("标记不适用");

    private final String zh;

    DispositionKind(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /** 该去向是否必须指明口径编码（别名与新建都要有落点）。 */
    public boolean requiresCaliberCode() {
        return this == ADD_ALIAS || this == CREATE_CALIBER;
    }

    /** 该去向是否必须填写理由（标记不适用属于「判定为无意义」，必须留下说法）。 */
    public boolean requiresReason() {
        return this == MARK_NOT_APPLICABLE;
    }
}