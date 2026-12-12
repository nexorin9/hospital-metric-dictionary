package com.hospital.metricdict.error;

import com.hospital.metricdict.events.MetricEventChannel;
import com.hospital.metricdict.events.MetricEventType;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 错误码双通道上报：SSE 推给浏览器 + 结构化日志落盘。
 *
 * <p><b>为什么必须是双通道而不是只留一条</b>：
 * 两条路的读者不同、失效时机也不同。只留 SSE，浏览器一关，错误就只剩栈——而写回失败、
 * 术语服务超时恰恰发生在夜班跑批时，那会儿没人盯着浏览器；只留日志，统计员在界面上点「确认」
 * 看到的是一个不动的转圈，他不会去翻日志，于是把这次失败当成系统卡死，重新点第三次。
 * 两条都留，成本是一次 publish 加一行 log，但把「谁在什么时候被什么错误码挡住」这个事实
 * 放到了两个正确的读者面前。
 *
 * <p><b>上屏与日志的消息是同一份脱敏文本</b>：不搞「日志里放详细、界面上放简略」那套两套话，
 * 避免两边对不上号、也让排障时怀疑到底看到的是不是同一件事。
 */
@Service
public class ErrorReporter {

    private static final Logger log = LoggerFactory.getLogger(ErrorReporter.class);

    /** 日志里最多保留几环 cause；再深基本是框架噪声，且会让单行日志变得没法 grep。 */
    private static final int LOG_CHAIN_DEPTH = 6;

    private final MetricEventChannel channel;

    public ErrorReporter(MetricEventChannel channel) {
        this.channel = channel;
    }

    /**
     * 上报一条错误码。{@code surface} 描述错误来自哪条接缝，{@code clientId} 描述是哪个浏览器会话。
     *
     * @return 推出去的事件 seq，便于测试断言「浏览器确实收到了」
     */
    public long report(String surface, String clientId, DictionaryException error) {
        return report(surface, clientId, error, null);
    }

    /** 带附加上下文的重载；{@code context} 里放口径编码、列名这类定位信息（同样会被脱敏）。 */
    public long report(String surface, String clientId, DictionaryException error, Map<String, Object> context) {
        if (error == null) {
            return -1L;
        }
        String message = error.getMessage() == null ? error.errorCode().defaultMessage() : error.getMessage();
        // 双保险：错误码本身带的消息本就在构造时脱敏过；这里再过一次是为了防住
        // 将来有人绕过 DictionaryException 直接把脏文本塞进 context。
        message = ErrorRedactor.redact(message);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("errorCode", error.code());
        detail.put("surface", surface);
        detail.put("message", message);
        detail.put("causeChain", error.describeChain());
        if (context != null && !context.isEmpty()) {
            Map<String, Object> safe = new LinkedHashMap<>();
            context.forEach((k, v) -> safe.put(k, v == null ? null : ErrorRedactor.redact(String.valueOf(v))));
            detail.put("context", safe);
        }

        long seq = channel.publish(MetricEventType.ERROR_SURFACED, clientId, message, detail).seq();

        // 日志侧用 key=value 而不是拼句子：等保留痕与日常 grep 都按 errorCode / surface 过滤，
        // 拼成一整句就只能全文搜。
        log.warn("errorCode={} surface={} clientId={} seq={} chain={}",
                error.code(), surface, clientId, seq,
                ErrorRedactor.describeChain(error, LOG_CHAIN_DEPTH));
        return seq;
    }

    /**
     * 上报任意底层异常：先经 {@link ErrorTranslator} 归码，再走双通道。
     * 这是集成客户端 catch 块里的推荐写法——一条代替「自己 new 异常 + 自己 report」。
     */
    public long reportRaw(ErrorTranslator.Surface surface, String clientId, Throwable raw) {
        DictionaryException error = ErrorTranslator.translate(surface, raw);
        return report(surface.label(), clientId, error);
    }
}
