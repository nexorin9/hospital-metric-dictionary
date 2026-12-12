package com.hospital.metricdict.events;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.Map;

/**
 * 一条推给界面的事件。
 *
 * <p>{@code seq} 是<b>全局单调递增</b>的事件序号，同时作为 SSE 的 {@code id:}，
 * 也就是断线重连时客户端带回来的 {@code Last-Event-ID}。序号由通道分配、只增不改，
 * 因此「同一事件不重复投递」这件事可以在服务端用序号比较判定，而不是靠客户端去重。
 *
 * <p>{@code clientId} 标识<b>这条事件由哪个院内端产生</b>（哪个浏览器窗口、哪次跑批），
 * 与通道连接本身的会话标识分开：连接会断，事件的生产者标识要能追溯到科务会上的具体一方。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MetricEvent(long seq,
                          MetricEventType type,
                          String clientId,
                          String summary,
                          Map<String, Object> detail,
                          Instant occurredAt) {

    public MetricEvent {
        detail = detail == null ? Map.of() : Map.copyOf(detail);
    }

    /** SSE {@code id:} / {@code Last-Event-ID} 使用的字符串序号。 */
    public String lastEventId() {
        return Long.toString(seq);
    }

    /** 界面着色档；随事件一起推出去，浏览器不必自己维护一张类型→颜色的对照表。 */
    @JsonProperty("severity")
    public String severity() {
        return type == null ? null : type.severity();
    }

    /** 界面显示名（新待确认映射 / 确认结果 / 写回失败）。 */
    @JsonProperty("label")
    public String label() {
        return type == null ? null : type.label();
    }
}
