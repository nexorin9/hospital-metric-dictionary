package com.hospital.metricdict.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.metricdict.events.MetricEvent;
import com.hospital.metricdict.events.MetricEventChannel;
import com.hospital.metricdict.events.MetricEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 实时事件通道的 HTTP 侧：一条 {@code text/event-stream} 长连接对应一个浏览器页签。
 *
 * <p>源产品的客户端接入/离开通知走的是自带的 Netty 事件总线。本服务是 Spring Web 栈，
 * 不再自带长连接服务器：连接由 Servlet 容器提供，<b>接入/离开的语义改由本通道承担</b>——
 * 连接建立即注册会话，断开即摘除会话，重连时用 {@code Last-Event-ID} 补齐断线期间的事件。
 * 对科室统计员而言，这两件事是同一件事：浏览器那个「实时事件」面板亮着还是灭着。
 *
 * <p>HTTP 头解析（含 {@code Last-Event-ID} 的引号容错）交给 Web 栈，因此源实现里的
 * 手写 header 解析器不移植——那部分能力由容器提供，且不改变任何业务语义。
 */
@RestController
@RequestMapping("/api/events")
public class SseChannelController {

    private static final Logger log = LoggerFactory.getLogger(SseChannelController.class);

    /** 长连接不设上限：常驻服务里这条连接本来就该一直挂着。 */
    private static final long EMITTER_TIMEOUT_MILLIS = 0L;

    private final MetricEventChannel channel;
    private final ObjectMapper mapper;

    /** SSE 写出不能占用请求线程，否则会卡住 servlet 容器的工作线程池。 */
    private final ExecutorService emitterThreads = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "sse-emitter");
        t.setDaemon(true);
        return t;
    });

    public SseChannelController(MetricEventChannel channel, ObjectMapper mapper) {
        this.channel = channel;
        this.mapper = mapper;
    }

    /**
     * GET /api/events/stream —— 建立 SSE 连接。
     *
     * <p>断线重连：浏览器把最后收到的事件序号放在 {@code Last-Event-ID} 请求头里带回来，
     * 通道据此补发该序号之后的最近事件（不重复、不漏），然后转入实时流。
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestHeader(value = "Last-Event-ID", required = false) String lastEventIdHeader,
                             @RequestParam(value = "clientId", required = false) String clientId) {
        long lastEventSeq = parseSeq(lastEventIdHeader);
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MILLIS);
        MetricEventChannel.EventSink sink = channel.subscribe(lastEventSeq);

        sink.bind(event -> writeEvent(emitter, event));
        prime(emitter);

        Runnable cleanup = () -> channel.unsubscribe(sink);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        emitterThreads.submit(sink::drain);
        log.info("事件通道接入 clientId={} lastEventId={} 在线会话={}",
                clientId == null ? "-" : clientId, lastEventIdHeader, channel.sinkCount());
        return emitter;
    }

    /** GET /api/events/status —— 通道自身状态，供界面角标与运维排查。 */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("onlineSessions", channel.sinkCount());
        m.put("currentSeq", channel.currentSeq());
        m.put("replayLimit", MetricEventChannel.REPLAY_LIMIT);
        Map<String, String> types = new LinkedHashMap<>();
        for (MetricEventType t : MetricEventType.values()) {
            types.put(t.wireName(), t.label());
        }
        m.put("eventTypes", types);
        return m;
    }

    private long parseSeq(String header) {
        if (header == null || header.isBlank()) {
            return 0L;
        }
        // 同 RFC 的 token 解析：允许客户端把序号用引号包起来
        String v = header.trim();
        if (v.length() >= 2 && v.charAt(0) == '"' && v.charAt(v.length() - 1) == '"') {
            v = v.substring(1, v.length() - 1);
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            // 序号坏了就当新连接从头收，不因为一个脏头把整条连接掐掉
            log.warn("Last-Event-ID 解析失败，按新连接处理：{}", header);
            return 0L;
        }
    }

    /**
     * 连接刚建立就先推一个注释帧（{@code :connected}）。
     *
     * <p>不这么做，响应头会一直压在容器缓冲区里，直到第一条真实事件到达才发出去：
     * 界面上的连接状态永远转不成「已连接」，上游客户端也会把这次连接当成挂死。
     * 注释帧不是事件，浏览器与本通道的断言都跳过它，只承担「通道已就绪」的握手作用。
     */
    private void prime(SseEmitter emitter) {
        try {
            emitter.send(SseEmitter.event().comment("connected"));
        } catch (IOException | IllegalStateException e) {
            log.warn("事件通道握手帧写出失败：{}", e.toString());
        }
    }

    private boolean writeEvent(SseEmitter emitter, MetricEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .id(event.lastEventId())
                    .name(event.type().wireName())
                    .data(mapper.writeValueAsString(event), MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException e) {
            // 连接已经断了：返回 false 让会话保留队列，等浏览器带 Last-Event-ID 重连补发
            log.debug("事件写出失败，等待客户端重连补发：seq={}", event.seq());
            return false;
        }
    }
}
