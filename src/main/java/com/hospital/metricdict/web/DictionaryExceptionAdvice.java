package com.hospital.metricdict.web;

import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.error.ErrorReporter;
import com.hospital.metricdict.error.ErrorTranslator;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.ModelAndView;

/**
 * 把 {@link DictionaryException} 统一转成带错误码的响应，并同步走上报双通道。
 *
 * <p>三条路形态不同但信息量一致：{@code /api/**} 回 JSON（接口调用方按 {@code error_code} 分支），
 * 其余路径回错误页（页面形态下院内同事看到的是中文原因，不是白屏或堆栈），
 * 任何一条路都同时把错误码推给浏览器事件通道、写进结构化日志——
 * 发起请求的那个页面可能早就关掉了，但事件通道里留着，后面接手的人刷新就能看到上一次卡在哪一步。
 *
 * <p>错误码一律<b>原样透出</b>，不吞不改。院内科务会上拿某个 {@code TERMS_NOT_CONFIGURED}
 * 来追「术语服务到底配没配」，靠的就是这里不把错误码吞掉。
 *
 * <p>兜底处理非 {@link DictionaryException} 的异常：漏网的 {@code SQLException}、NPE
 * 之类若直接冒到容器默认页，界面上只剩一串栈、事件通道里什么都没有，
 * 等于前面这套错误码白建。这里统一归码后走同一条通道。
 */
@ControllerAdvice
public class DictionaryExceptionAdvice {

    private final ErrorReporter errorReporter;

    public DictionaryExceptionAdvice(ErrorReporter errorReporter) {
        this.errorReporter = errorReporter;
    }

    @ExceptionHandler(DictionaryException.class)
    public Object handle(DictionaryException e, HttpServletRequest request) {
        errorReporter.report(surfaceOf(request), clientIdOf(request), e,
                Map.of("path", String.valueOf(request.getRequestURI())));
        boolean api = request.getRequestURI() != null && request.getRequestURI().startsWith("/api/");
        if (api) {
            return ResponseEntity.status(statusOf(e))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new ApiError(e.code(), e.getMessage()));
        }
        ModelAndView mav = new ModelAndView("error");
        mav.setStatus(HttpStatus.OK);
        mav.addObject("error_code", e.code());
        mav.addObject("message", e.getMessage());
        return mav;
    }

    /**
     * 兜底处理器：把没被归码的异常收进同一套通道。
     *
     * <p>不打印原始栈到响应体，只把归码后的脱敏链放进 detail——界面不该看见 Java 栈，
     * 但运维在日志里能顺着 {@code causeChain} 找到第一现场。
     */
    @ExceptionHandler(Throwable.class)
    public Object handleUnexpected(Throwable raw, HttpServletRequest request) {
        DictionaryException e = ErrorTranslator.translate(
                ErrorTranslator.Surface.REQUEST, raw);
        errorReporter.report(surfaceOf(request), clientIdOf(request), e,
                Map.of("path", String.valueOf(request.getRequestURI()),
                        "origin", raw.getClass().getSimpleName()));
        boolean api = request.getRequestURI() != null && request.getRequestURI().startsWith("/api/");
        if (api) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new ApiError(e.code(), e.getMessage()));
        }
        ModelAndView mav = new ModelAndView("error");
        mav.setStatus(HttpStatus.OK);
        mav.addObject("error_code", e.code());
        mav.addObject("message", e.getMessage());
        return mav;
    }

    /** 事件 detail 里标注这条错误来自页面还是接口，便于统计员区分「我点的」与「跑批的」。 */
    private static String surfaceOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri != null && uri.startsWith("/api/") ? "HTTP 接口" : "浏览器页面";
    }

    /**
     * 事件里的 {@code clientId} 沿用本项目既有语义——「哪个院内端触发的」，
     * 确认流程给的是 {@code 视图名#列序}，SSE 通道给的是 {@code web}。
     *
     * <p>这里给请求路径而不是 HttpSession 会话号：会话号在没登录态时是 null，
     * 且为了取它还得 {@code getSession(true)} 新建一个会话——在异常处理器里为了打一条日志
     * 给每个踩坑的匿名请求发一张会话票，不值当。真要追「哪次跑批点的」，
     * 路径加上日志里的 confirmRequest 已足够定位。
     */
    private static String clientIdOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null || uri.isBlank() ? "unknown" : uri;
    }

    /** 数据库未配置属于部署问题（401/500 不贴切），用 503 让调用方一眼看出是「没配」而非「写错了」。 */
    private static HttpStatus statusOf(DictionaryException e) {
        return switch (e.code()) {
            case "DB_NOT_CONFIGURED", "TERMS_NOT_CONFIGURED", "DICT_NOT_CONFIGURED" -> HttpStatus.SERVICE_UNAVAILABLE;
            case "REQUEST_UNMAPPED", "EXPRESSION_NO_CRITERION" -> HttpStatus.UNPROCESSABLE_ENTITY;
            default -> HttpStatus.BAD_REQUEST;
        };
    }

    public record ApiError(String error_code, String message) {
    }
}
