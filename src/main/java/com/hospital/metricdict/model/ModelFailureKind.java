package com.hospital.metricdict.model;

import com.hospital.metricdict.error.DictionaryErrorCode;

/**
 * 模型调用的失败类别。四种网络语义必须分开，理由很实际：
 * 信息科看到「连不通」会去查网络与防火墙，看到「拒绝请求」会去查凭据与模型名，
 * 看到「超时」会去查院内出网策略。混成一句「模型不可用」，三处排查方向就都没了。
 *
 * <p>另外两类（未配置 / 结构不合法）是配置与协议缺陷，不是运行故障：
 * 未配置时整条模型路径不产出候选（由确定性路径独立承担），
 * 结构不合法时<b>严禁</b>按首字段兜底取一个值蒙混过去。
 */
public enum ModelFailureKind {

    /** {@code MODEL_BASE_URL} 为空：模型路径本轮不产出候选，不回落任何本地假模型。 */
    NOT_CONFIGURED(DictionaryErrorCode.MODEL_NOT_CONFIGURED, "未配置对接端点"),

    /** 响应在 {@code MODEL_TIMEOUT} 内没回来。 */
    TIMEOUT(DictionaryErrorCode.MODEL_TIMEOUT, "超时"),

    /** 连接被拒 / DNS 解析失败 / 网络层不通。 */
    CONNECTION_REFUSED(DictionaryErrorCode.MODEL_CONNECTION_FAILED, "连不通"),

    /** 服务端返回 4xx：凭据、模型名或请求体不合协议。 */
    CLIENT_ERROR(DictionaryErrorCode.MODEL_CLIENT_ERROR, "请求被拒（4xx）"),

    /** 服务端返回 5xx。 */
    SERVER_ERROR(DictionaryErrorCode.MODEL_SERVER_ERROR, "服务端错误（5xx）"),

    /** 返回体不是约定 schema：字段缺失、类型不对，或模型凭空造了候选集外的口径。 */
    SCHEMA_INVALID(DictionaryErrorCode.MODEL_SCHEMA_INVALID, "返回体结构不合法");

    private final DictionaryErrorCode errorCode;
    private final String zh;

    ModelFailureKind(DictionaryErrorCode errorCode, String zh) {
        this.errorCode = errorCode;
        this.zh = zh;
    }

    public DictionaryErrorCode errorCode() {
        return errorCode;
    }

    public String zh() {
        return zh;
    }
}