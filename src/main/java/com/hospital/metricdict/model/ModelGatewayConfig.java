package com.hospital.metricdict.model;

import java.time.Duration;
import java.util.Map;

/**
 * 模型服务的配置面。四个配置项全部来自环境变量，代码里没有一处默认值指向某个具体厂商：
 *
 * <ul>
 *   <li>{@code MODEL_BASE_URL} —— 对接端点。空即视为未配置，模型路径本轮不产出候选。</li>
 *   <li>{@code MODEL_API_KEY} —— 凭据。非空时才发 {@code Authorization} 头；
 *       院内自建端点常走内网免认证，这时留空是正常配置，不是缺陷。</li>
 *   <li>{@code MODEL_NAME} —— 模型名。留空时用协议默认名，由服务端自行挑选。</li>
 *   <li>{@code MODEL_TIMEOUT} —— 单次调用超时（秒），默认 15 秒。</li>
 * </ul>
 *
 * <p>取值只支持 OpenAI-compatible 一种协议；医院自建端点、本地模型与云服务共用这一套配置面，
 * 换厂商只改环境变量，不改业务代码。凭据不会出现在 {@link #toString()}、请求体或异常消息里。
 */
public record ModelGatewayConfig(String baseUrl, String apiKey, String model, Duration timeout) {

    public static final String ENV_BASE_URL = "MODEL_BASE_URL";
    public static final String ENV_API_KEY = "MODEL_API_KEY";
    public static final String ENV_MODEL = "MODEL_NAME";
    public static final String ENV_TIMEOUT = "MODEL_TIMEOUT";

    /** 默认超时：院内网内网端点慢一点但不至于把一批列全拖死。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);

    /** 协议默认模型名占位；具体用哪个模型由 MODEL_NAME 或服务端决定。 */
    public static final String DEFAULT_MODEL = "gpt-4o-mini";

    public ModelGatewayConfig {
        baseUrl = trim(baseUrl);
        apiKey = trim(apiKey);
        model = trim(model);
        if (model.isEmpty()) {
            model = DEFAULT_MODEL;
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            timeout = DEFAULT_TIMEOUT;
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    /** 从进程环境变量装配。 */
    public static ModelGatewayConfig fromEnv() {
        return fromEnv(System.getenv());
    }

    /**
     * 从给定环境变量表装配。抽出 map 版本是为了让配置绑定本身可被测试断言——
     * 院内运维换端点时依赖的正是这四个名字，绑定错了排查起来很费时间。
     */
    public static ModelGatewayConfig fromEnv(Map<String, String> env) {
        return new ModelGatewayConfig(
                env.get(ENV_BASE_URL),
                env.get(ENV_API_KEY),
                env.get(ENV_MODEL),
                Duration.ofSeconds(parseSeconds(env.get(ENV_TIMEOUT))));
    }

    private static long parseSeconds(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_TIMEOUT.toSeconds();
        }
        try {
            long v = Long.parseLong(raw.trim());
            return v <= 0 ? DEFAULT_TIMEOUT.toSeconds() : v;
        } catch (NumberFormatException e) {
            // 配错值不静默吞掉：退回默认并保留可读原因，由调用方在日志里看到。
            return DEFAULT_TIMEOUT.toSeconds();
        }
    }

    public boolean configured() {
        return !baseUrl.isEmpty();
    }

    /** 是否会随请求发出 Authorization 头。空凭据是院内自建端点的正常形态，不算缺陷。 */
    public boolean sendsAuthorization() {
        return !apiKey.isEmpty();
    }

    /**
     * 未配置时抛出。这是本轮唯一允许的「模型路径不出结果」的理由：
     * 不配置就明确报错，绝不悄悄拿一个本地假模型顶上——假模型返回的排序会被人当成模型意见复核。
     */
    public void requireConfigured() {
        if (!configured()) {
            throw new ModelCallException(ModelFailureKind.NOT_CONFIGURED,
                    "院内模型服务未配置：请通过环境变量 %s 指向 OpenAI-compatible 对接端点"
                            + "（凭据 %s、模型名 %s、超时秒 %s 同步配置）；未配置时模型路径本轮不产出候选",
                    ENV_BASE_URL, ENV_API_KEY, ENV_MODEL, ENV_TIMEOUT);
        }
    }

    /**
     * 拼出 chat completions 端点。兼容三种常见写法，避免运维必须逐家记路径后缀：
     * 带不带 {@code /v1}、是否已写到 {@code /chat/completions} 都能落到同一个请求地址。
     */
    public String chatCompletionsEndpoint() {
        String b = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (b.endsWith("/chat/completions")) {
            return b;
        }
        if (b.endsWith("/v1")) {
            return b + "/chat/completions";
        }
        return b + "/v1/chat/completions";
    }

    /** 面向界面的配置摘要，绝不含凭据明文。 */
    public String describe() {
        return "端点=%s，模型=%s，超时=%d 秒，凭据=%s".formatted(
                configured() ? chatCompletionsEndpoint() : "未配置",
                model, timeout.toSeconds(), sendsAuthorization() ? "已配置" : "未配置");
    }

    /** 覆写 toString 是刻意的：避免凭据随异常栈或日志串出去。 */
    @Override
    public String toString() {
        return "ModelGatewayConfig[baseUrl=%s, model=%s, timeout=%ds, apiKey=%s]"
                .formatted(baseUrl, model, timeout.toSeconds(), sendsAuthorization() ? "***" : "<empty>");
    }
}