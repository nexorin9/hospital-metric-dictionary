package com.hospital.metricdict.error;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 对外消息脱敏：令牌、连接串口令、内部绝对路径、SQL 语句一律不外泄。
 *
 * <p><b>为什么脱敏必须发生在异常这一层，而不是只在界面层</b>：本产品的错误会同时走两条路——
 * SSE 推给浏览器、{@code application.log} 落盘。界面可以不渲染消息，但日志会被运维直接打开、
 * 会被打包发到开发群、会在等保测评时被翻出来。只要原始 cause 进了日志，界面层再小心也没有用。
 * 所以脱敏做在消息生成这一刻，{@link DictionaryException} 一构造出来的 {@code getMessage()}
 * 就是可以直接外发的。
 *
 * <p><b>为什么要按「已知密钥 + 通用形状」两层做</b>：只按已知密钥（环境变量里读到的真值）脱敏，
 * 换个环境变量名就漏；只按通用形状（{@code password=}、{@code Bearer }）脱敏，又挡不住
 * 「口令本身就是一段没有标识符的裸字符串、直接被异常消息带出来」的情况。两层都做才闭合。
 *
 * <p>脱敏是<b>替换而不是删除</b>：{@code ***} 占位留在原位，读者仍看得出「这里原本有个口令」，
 * 从而知道要回去查配置，而不是面对一句莫名其妙短了一截的句子。
 */
public final class ErrorRedactor {

    /** 替换占位。保留占位是为了让读到消息的人知道「这里有东西被挡住了」，而不是句子莫名其妙短了一截。 */
    public static final String MASK = "***";

    /** 第一层：按环境变量里读到的真值脱敏。变量名与各集成客户端保持同一份约定。 */
    private static final List<String> SECRET_ENV_KEYS = List.of(
            "HOSP_DB_PASSWORD",
            "TERMINOLOGY_TOKEN",
            "DICT_WRITE_TOKEN",
            "MODEL_API_KEY");

    /** 连接串里的 user:password@ 形状；主机名保留，院内定位端点时还要用。 */
    private static final Pattern URL_CREDENTIALS =
            Pattern.compile("(?i)([a-z][a-z0-9+.\\-]*://)([^/@\\s:]+):([^/@\\s]+)@");

    /** key=value 形状：覆盖 query string 与 application.properties 内联写法。 */
    private static final Pattern KEY_VALUE_SECRET = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|token|api[_-]?key|secret|authorization|bearer)"
                    + "\\s*[=:]\\s*\"?[^\"'\\s,;&}\\]>]+");

    /** 头部的 Authorization 值：{@code Authorization: Bearer eyJ...} 这一类。 */
    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9\\-._~+/=]{8,}");

    /**
     * Windows 绝对路径（含反斜杠与正斜杠两种写法）。
     *
     * <p>盘符前加了一个「前面不能紧跟字母数字」的前置断言。这一条不是洁癖：
     * 不加它时 {@code http://127.0.0.1:8080/fhir/metadata} 里的 {@code p://…} 会被
     * 当成盘符 {@code P:}，整条 URL 变成 {@code <内部路径>}——而院内报障第一句要问的
     * 恰恰是「连的是哪台机器哪个端口」。URL 的盘符位前面必然还有一个字母（{@code h-t-t-p} 的 t），
     * 真正的 Windows 路径前面则是空白、引号或中文，不受这个断言影响。
     */
    private static final Pattern WINDOWS_PATH =
            Pattern.compile("(?i)(?<![A-Za-z0-9])[A-Z]:[\\\\/](?:[^\\s\"'<>|:*?\\r\\n]+[\\\\/]?)+");

    /** Unix 绝对路径：只认常见的部署根目录，避免把 {@code /api/expand} 这类接口路径误伤。 */
    private static final Pattern UNIX_PATH = Pattern.compile(
            "(?<!\\w)/(?:home|root|opt|etc|var|usr|tmp|srv|data)(?:/[^\\s\"'<>]*)+");

    private ErrorRedactor() {
    }

    /** 脱敏一段任意文本；{@code null} 原样返回。 */
    public static String redact(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String s = raw;
        // 第一层：环境变量里读到的真值。放在最前面，因为它对形状无假设，一个裸口令也能挡住。
        for (String key : SECRET_ENV_KEYS) {
            String secret = System.getenv(key);
            if (secret != null && secret.length() >= 4) {
                s = s.replace(secret, MASK);
            }
        }
        // 第二层：通用形状
        s = URL_CREDENTIALS.matcher(s).replaceAll(m -> m.group(1) + m.group(2) + ":" + MASK + "@");
        s = BEARER.matcher(s).replaceAll("Bearer " + MASK);
        s = KEY_VALUE_SECRET.matcher(s).replaceAll(m -> m.group(1) + "=" + MASK);
        s = WINDOWS_PATH.matcher(s).replaceAll("<内部路径>");
        s = UNIX_PATH.matcher(s).replaceAll("<内部路径>");
        return s;
    }

    /** 判断一段文本里是否还残留可疑的凭据形状，供自检与测试断言使用。 */
    public static boolean looksSensitive(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        if (URL_CREDENTIALS.matcher(raw).find() || BEARER.matcher(raw).find()
                || KEY_VALUE_SECRET.matcher(raw).find()
                || WINDOWS_PATH.matcher(raw).find() || UNIX_PATH.matcher(raw).find()) {
            return true;
        }
        for (String key : SECRET_ENV_KEYS) {
            String secret = System.getenv(key);
            if (secret != null && secret.length() >= 4 && raw.contains(secret)) {
                return true;
            }
        }
        return false;
    }

    /** 提取异常链上每一环的「类型名 + 脱敏后消息」，供日志与 SSE 的 detail 使用。 */
    public static String describeChain(Throwable t, int maxDepth) {
        if (t == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < maxDepth) {
            if (depth > 0) {
                sb.append(" <- ");
            }
            sb.append(cur.getClass().getSimpleName());
            String msg = cur.getMessage();
            if (msg != null && !msg.isBlank()) {
                sb.append(": ").append(redact(msg));
            }
            Throwable next = cur.getCause();
            // 自引用（把自身设成 cause）会让链遍历变成死循环，这里断一下
            if (next == cur) {
                break;
            }
            cur = next;
            depth++;
        }
        return sb.toString();
    }
}