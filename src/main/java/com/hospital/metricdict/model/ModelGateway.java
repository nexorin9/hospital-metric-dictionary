package com.hospital.metricdict.model;

import com.hospital.metricdict.prompt.PromptIdentity;
import com.hospital.metricdict.prompt.PromptTemplateRef;

/**
 * 模型网关——业务层唯一能碰模型的入口。
 *
 * <p>存在的理由是<b>只有一种协议</b>：院内可能接公有云端点、可能接自建推理服务、
 * 可能接本地部署模型，但对业务代码而言它们都是「OpenAI-compatible 的 chat completions」。
 * 只要业务层拿到的是本接口，换厂商就只是改四个环境变量；一旦哪处业务代码开始
 * 直接 import 某个厂商 SDK，本接口就形同虚设。
 *
 * <p>契约三条，违反任何一条都算实现不合格：
 * <ol>
 *   <li>未配置（{@code MODEL_BASE_URL} 为空）时 {@link #configured()} 返回 false，
 *       {@link #rank} 抛 {@link ModelFailureKind#NOT_CONFIGURED}——<b>不回落本地假模型</b>；</li>
 *   <li>返回值只表达「候选集内谁更像是这一列」，<b>不表达任何生效决定</b>；
 *       模型输出落 待确认，由人工确认动作推进口径状态；</li>
 *   <li>网络语义分类（超时/连不通/4xx/5xx）与结构不合法分开报，
 *       且结构不合法时<b>不允许按首字段兜底</b>取值。</li>
 * </ol>
 */
public interface ModelGateway {

    /** 对接端点是否已配置。未配置时业务层走确定性路径，不调本接口。 */
    boolean configured();

    /**
     * 对候选集内的口径做语义排序，并给出一句人话理由。
     *
     * @throws ModelCallException 未配置 / 超时 / 连不通 / 4xx / 5xx / 返回体结构不合法
     */
    ModelRanking rank(ModelRankingRequest request);

    /** 面向界面的配置摘要，不得含凭据明文。 */
    String describe();

    /**
     * 本次调用挂的模型名。
     *
     * <p>刻意<b>不是</b>从审计元数据里反查：超时、连不通这类降级发生在
     * 响应回来之前，此时 {@link #describe()} 只说明端点、{@code meta} 也压根不存在，
     * 若不单独留这一位，审计行的模型名就会是空的。排障时要回答的是
     * 「是哪个模型超时的」，一个空名字等于把问题又推回给排障的人。
     *
     * <p>默认空串：没有网关实现的降级行本就与模型无关，不该硬造一个名字。
     */
    default String modelName() {
        return "";
    }

    /**
     * 本次调用打算用的提示模板指针（模板 id + 当前版本 + 指纹），供降级 / 未配置行
     * 也标得出「当时挂的是哪张模板」。
     *
     * <p>做成 {@code default} 且默认「未挂模板」：降级发生时请求根本没发出去，
     * 没有网关实现也应该因此编译不过。版本号 0 的行在回放里一眼可辨——
     * 它意味着「这次结果根本没经过模型」。
     */
    default PromptTemplateRef promptTemplateRef() {
        return PromptTemplateRef.none();
    }

    /**
     * 本次调用的完整提示身份：模板指针 + 拼装进请求体的整段提示的 SHA-1。
     * 默认 {@link PromptIdentity#none()}，由真正拼装请求体的实现覆写。
     */
    default PromptIdentity promptIdentity(ModelRankingRequest request) {
        return PromptIdentity.none();
    }
}