package com.hospital.metricdict.integration;

import com.hospital.metricdict.error.DictionaryErrorCode;

/**
 * 一次写回往返的结果。三个终态与界面文案一一对应，<b>只有 {@code ok=true} 才允许
 * 把本地口径置为「已发布」</b>；其余两态一律保持「待确认」并进重放队列入口。
 *
 * @param endpoint 端点标识（供日志与重放定位，不含凭据）
 * @param method   HTTP 方法
 * @param httpStatus 对端状态码；不可达时为 0
 * @param ok       是否写回成功
 * @param errorCode 失败时的稳定机器码；成功时为空串
 * @param message  面向信息科的可读说明
 */
public record WriteBackResult(String endpoint, String method, int httpStatus,
                              boolean ok, String errorCode, String message) {

    public static WriteBackResult success(String endpoint, String method, int httpStatus, String message) {
        return new WriteBackResult(endpoint, method, httpStatus, true, "", message);
    }

    public static WriteBackResult failure(String endpoint, String method, int httpStatus,
                                          DictionaryErrorCode code, String message) {
        return new WriteBackResult(endpoint, method, httpStatus, false, code.name(), message);
    }

    /** 本地状态与审计一律以本字段为准；不得因为「请求已发出」就当成写回成功。 */
    public boolean isOk() {
        return ok;
    }

    /** 界面上的三态文案。 */
    public String stateText() {
        if (ok) {
            return "已写回院内主数据";
        }
        return "写回未成功，口径保持待确认";
    }
}