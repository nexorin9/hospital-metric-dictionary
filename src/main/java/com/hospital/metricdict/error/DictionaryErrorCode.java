package com.hospital.metricdict.error;

/**
 * 院内口径字典统一错误码。每个错误码绑定一条可读中文消息，
 * 供界面与日志共用；错误码本身是稳定的机器可读标识。
 */
public enum DictionaryErrorCode {

    MISSING_FIELD("口径实体必填字段缺失，拒绝入库"),
    INVALID_REQUEST("请求参数不合法，本次请求未被受理"),
    INVALID_FIELD("口径实体字段取值非法，拒绝入库"),
    DUPLICATE_CALIBER_VERSION("同一口径编码与版本号已存在，拒绝重复入库"),
    PARENT_NOT_FOUND("父级口径编码在院内字典中不存在"),
    PARENT_CYCLE("父级链出现回环，无法确定层级归属"),
    VERSION_CHAIN_BROKEN("版本链断裂：上一版本在字典中不存在"),
    CALIBER_NOT_FOUND("口径编码在院内字典中不存在"),
    ILLEGAL_TRANSITION("口径业务状态迁移不在合法迁移表内，拒绝推进"),
    NON_HUMAN_TRANSITION_REJECTED("非人工确认路径不得推进口径状态，模型输出一律落 待确认"),
    ROLLBACK_TARGET_NOT_ARCHIVED("回滚来源版本未处于已废止归档态，拒绝生成回滚版本"),
    AUDIT_NOT_PERSISTED("口径状态变更审计写入失败，状态推进已回滚"),
    CYCLE_BLOCKS_PUBLISH("口径依赖存在回环，无法确定重算顺序，已阻断发布"),
    CYCLE_EXEMPTION_REASON_MISSING("依赖环放行必须填写操作人与理由，无理由不予放行"),
    DB_NOT_CONFIGURED("院内字典存储未配置"),
    DB_UNAVAILABLE("院内字典存储不可用"),
    EXPRESSION_SYNTAX_ERROR("口径展开表达式语法非法"),
    MISSING_ENGINE("校验/派生规则引擎缺失"),
    RULE_FILE_MISSING("规则文件在规则目录中不存在，未分发到任何引擎，已阻断发布"),
    RULE_SYNTAX_ERROR("规则源码语法非法，已阻断发布"),
    RULE_EVALUATION_FAILED("规则求值过程失败，本列标未判定，未采信任何半成品结果"),
    EXPRESSION_NO_CRITERION("展开表达式未给出任何口径筛选条件"),
    REQUEST_UNMAPPED("取数诉求句未抽取出任何可映射的口径关键词"),
    TERMS_NOT_CONFIGURED("院内术语服务对接端点未配置"),
    COLUMN_ORDINAL_CONFLICT("同一报表视图内列序号已被另一列名占用，列实体绑定三元组冲突"),
    FINGERPRINT_MISMATCH("样例值指纹与已登记映射不一致，样例形态已变，需重新确认"),
    SAMPLE_NOT_DEIDENTIFIED("样例值疑似患者可识别明细，未脱敏，拒绝入库"),
    SAMPLE_LIMIT_EXCEEDED("单列样例值条数超出上限，拒绝入库"),
    COLUMN_NOT_FOUND("报表列在导出列登记表中不存在"),
    CONFLICT("同一条映射已被他人先行确认，本次确认不予覆盖，先到者的确认结果保持不变"),
    MODEL_NOT_CONFIGURED("院内模型服务对接端点未配置，模型路径本轮不产出候选"),
    MODEL_SCHEMA_INVALID("模型返回体不符合约定 schema，拒绝按首字段兜底取值"),
    MODEL_TIMEOUT("模型服务响应超时，本轮退回确定性路径"),
    MODEL_CONNECTION_FAILED("模型服务连不通，本轮退回确定性路径"),
    MODEL_CLIENT_ERROR("模型服务拒绝本次请求（4xx），本轮退回确定性路径"),
    MODEL_SERVER_ERROR("模型服务内部错误（5xx），本轮退回确定性路径"),

    // —— 提示模板版本管理（回放「当时用的是哪一版提示」）——
    PROMPT_TEMPLATE_NOT_REGISTERED("提示模板未登记任何版本，拒绝凭空拼一份提示外发"),
    PROMPT_TEMPLATE_VERSION_NOT_FOUND("提示模板版本在版本表中不存在，出具差异前不得拿当前版顶替"),
    PROMPT_TEMPLATE_NOT_PERSISTED("提示模板版本表未接入，无法出具版本差异视图"),
    REPLAY_NOT_FOUND("该口径或列在本轮审计中没有任何模型调用记录，无可回放"),

    // —— 集成面 A：院内只读报表库 / 视图（JDBC，只读）——
    DB_DRIVER_MISSING("院内报表库缺少对应 JDBC 驱动，未安装驱动不做静默猜测"),
    DB_CONNECT_FAILED("院内报表库连接失败，未取到任何导出表头"),
    DB_VIEW_NOT_FOUND("院内报表库中配置的导出视图不存在"),
    DB_READ_ONLY_VIOLATION("对院内只读报表库发起了写语句，已拒绝"),
    DB_AUTH_FAILED("院内报表库拒绝当前只读账号认证，口令或账号需信息科核对"),
    DB_RESPONSE_INVALID("院内报表库取回的列元数据不符合约定结构，未取到任何导出表头"),

    // —— 集成面 B：院内 FHIR R4 术语服务（只读）——
    TERMS_UNREACHABLE("院内术语服务连不通，本列标未判定"),
    TERMS_TIMEOUT("院内术语服务响应超时，本列标未判定，未按时限保护的请求已放弃"),
    TERMS_CLIENT_ERROR("院内术语服务拒绝本次请求（4xx），本列标未判定"),
    TERMS_SERVER_ERROR("院内术语服务内部错误（5xx），本列标未判定"),
    TERMS_RESPONSE_MALFORMED("院内术语服务返回体不符合 FHIR R4 Parameters 结构，拒绝按猜测取值"),
    TERMS_TOTAL_MISMATCH("术语服务返回的 total 与 return 条数不一致，拒绝按部分结果挂载口径"),
    TERMINOLOGY_VERSION_UNSUPPORTED("院内术语服务声明的 FHIR 主版本不在本产品支持范围内，拒绝在未确认版本上继续对接"),
    TERMINOLOGY_OP_UNSUPPORTED("院内术语服务未在 CapabilityStatement 中声明所需操作，拒绝靠猜测调用不存在的操作"),
    TERMS_EMPTY_RESULT("术语服务返回 total=0，未判定该列是否存在对照关系，不得当作无映射"),

    // —— 集成面 C：院内指标字典主数据写回（写入）——
    DICT_NOT_CONFIGURED("院内主数据写回服务未接入，口径一律不得置已发布"),
    DICT_UNREACHABLE("院内主数据服务连不通，口径保持待确认待重放"),
    DICT_CLIENT_ERROR("院内主数据服务拒绝本次写回（4xx），口径保持待确认待重放"),
    DICT_SERVER_ERROR("院内主数据服务内部错误（5xx），口径保持待确认待重放"),
    DICT_RESPONSE_MALFORMED("院内主数据服务返回体不符合约定字段规范，拒绝按猜测认定写回成功"),

    // —— 集成面 C：失败重放队列 ——
    DICT_REPLAY_NOT_FOUND("该口径版本在待重放队列中没有未完成条目，本次未发起任何请求"),
    DICT_REPLAY_NEEDS_HUMAN("该待重放条目已连续失败达重试上限，自动重试已停止，须人工判断后再决定"),
    DICT_REPLAY_PAYLOAD_LOST("待重放条目登记时的请求体已不可还原，拒绝凭猜测重建写回内容"),
    // —— 置信度阈值策略：阈值可调，但每一次调整都要留得住 ——
    THRESHOLD_OUT_OF_RANGE("置信度阈值取值越界，须在 [0,1] 内，拒绝落盘"),
    THRESHOLD_CHANGE_NOT_AUDITED("置信度阈值变更审计写入失败，新阈值不予生效，沿用原阈值"),
    THRESHOLD_AUDIT_NOT_CONFIGURED("置信度阈值审计仓储未接入，本次阈值不允许变更"),

    // —— 挂不上的列：清单归集与「禁止兜底归类」强制断言 ——
    FALLBACK_BELOW_THRESHOLD("低于该路径置信度阈值的候选被当作兜底结果返回，禁止按最近邻归类"),
    UNMAPPED_DISPOSITION_INVALID("挂不上列的处置去向与所填字段不自洽，拒绝落库"),
    UNMAPPED_DISPOSITION_NOT_AUDITED("挂不上列的处置去向审计写入失败，本次处置不予生效"),
    CSV_ENCODING_UNDETECTABLE("导出表编码探测失败，拒绝按猜测编码解码入库"),
    CSV_ROW_MALFORMED("导出表存在无法解析的记录，拒绝按猜测边界入库"),
    CSV_HEADER_EMPTY("导出表没有可用表头，无法建立列清单"),
    CSV_TOO_MANY_FIELDS("导出表单行字段数超出上限，判定为非本产品可处理的导出表");

    private final String defaultMessage;

    DictionaryErrorCode(String defaultMessage) {
        this.defaultMessage = defaultMessage;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}