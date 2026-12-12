package com.hospital.metricdict.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 端到端验收：启动服务 → 首页可渲染 → SSE 连接建立 → 投递事件后客户端收到 → 断线重连不重复。
 *
 * <p>这里走真实 HTTP 端口（{@code webEnvironment = RANDOM_PORT}）而不是 MockMvc：SSE 是长连接，
 * MockMvc 的异步派发在断言上很脆；真实端口 + {@code java.net.http} 客户端连的是同一个
 * {@code text/event-stream} 端点，断言到的就是浏览器实际收到的字节流。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"dict.sample-mode=true", "fhir.terminology.base=", "fhir.terminology.token="})
@DisplayName("常驻服务 Web 基座与 SSE 推送通道")
class SseChannelIT {

    @LocalServerPort
    int port;

    @Autowired
    MetricEventChannel channel;

    @Autowired
    ObjectMapper mapper;

    private final List<SseReader> opened = new ArrayList<>();

    @BeforeEach
    void cleanTrack() {
        opened.clear();
    }

    @AfterEach
    void closeAll() {
        for (SseReader r : opened) {
            r.close();
        }
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    // ---------------------------------------------------------------- 首页基座

    @Test
    @DisplayName("GET / 返回 200 且渲染主屏骨架")
    void homePageRenders() throws Exception {
        HttpResponse<String> resp = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url("/"))).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.headers().firstValue("Content-Type")).hasValueSatisfying(
                ct -> assertThat(ct).contains("text/html"));
        // 主屏骨架：标题、实时事件面板、术语对接状态提示
        assertThat(resp.body())
                .contains("统计口径字典")
                .contains("实时事件")
                .contains("/api/events/stream")
                .contains("未配置对接端点");
    }

    // ---------------------------------------------------------------- 通道连通

    @Test
    @DisplayName("建立 text/event-stream 连接后，投递的 new-pending-mapping 被客户端收到")
    void eventIsDeliveredToClient() throws Exception {
        SseReader first = open(null);

        MetricEvent published = channel.publish(MetricEventType.NEW_PENDING_MAPPING, "web",
                "《住院次均费用》v3 待确认", Map.of("caliberCode", "COST_AVG_INPAT", "version", 3));
        assertThat(published.seq()).isPositive();

        await().atMost(Duration.ofSeconds(15)).until(() -> !first.frames().isEmpty());

        Frame frame = first.frames().get(0);
        assertThat(frame.event()).isEqualTo("new-pending-mapping");
        assertThat(frame.id()).isEqualTo(Long.toString(published.seq()));

        JsonNode data = mapper.readTree(frame.data());
        assertThat(data.get("seq").asLong()).isEqualTo(published.seq());
        // JSON 里的 type 用线名（不是 Java 枚举名）；severity / label 一并推给界面
        assertThat(data.get("type").asText()).isEqualTo("new-pending-mapping");
        assertThat(data.get("severity").asText()).isEqualTo("warn");
        assertThat(data.get("label").asText()).isEqualTo("新待确认映射");
        assertThat(data.get("summary").asText()).isEqualTo("《住院次均费用》v3 待确认");
        assertThat(data.get("detail").get("caliberCode").asText()).isEqualTo("COST_AVG_INPAT");
        assertThat(data.get("occurredAt").asText()).isNotBlank();
    }

    @Test
    @DisplayName("SSE 响应头为 text/event-stream，通道状态接口给出在线会话数")
    void streamContentTypeAndStatus() throws Exception {
        SseReader reader = open(null);
        await().atMost(Duration.ofSeconds(15)).until(() -> channel.sinkCount() >= 1);

        HttpResponse<String> status = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url("/api/events/status"))).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(status.statusCode()).isEqualTo(200);
        JsonNode body = mapper.readTree(status.body());
        assertThat(body.get("onlineSessions").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(body.get("replayLimit").asInt()).isEqualTo(MetricEventChannel.REPLAY_LIMIT);
        // 五类事件逐字对齐事件目录：并发确认冲突单列一类，不与「确认成功」合并，
        // 少写一类会让人以为后到的那次确认也生效了；运行期错误码单列一类，
        // 不与「写回失败」合并，否则一次术语服务超时会伪装成写回失败刷屏。
        assertThat(body.get("eventTypes").fieldNames()).toIterable()
                .containsExactlyInAnyOrder("new-pending-mapping", "mapping-confirmed",
                        "writeback-failed", "mapping-conflict", "error-surfaced");
        assertThat(reader.frames()).isEmpty();   // 尚未投递事件时不会凭空推东西
    }

    // ---------------------------------------------------------------- 多客户端

    @Test
    @DisplayName("多个客户端同时接入，同一条事件各自收到一次")
    void multipleClientsReceiveSameEvent() throws Exception {
        SseReader left = open(null);
        SseReader right = open(null);
        await().atMost(Duration.ofSeconds(15)).until(() -> channel.sinkCount() >= 2);

        MetricEvent published = channel.publish(MetricEventType.MAPPING_CONFIRMED, "caliber-admin",
                "《门诊诊断人次》v2 已确认", Map.of("caliberCode", "OUTPAT_DIAG_VISITS"));

        await().atMost(Duration.ofSeconds(15)).until(() -> !left.frames().isEmpty() && !right.frames().isEmpty());

        for (SseReader reader : List.of(left, right)) {
            assertThat(reader.frames()).hasSize(1);
            assertThat(reader.frames().get(0).id()).isEqualTo(Long.toString(published.seq()));
            assertThat(reader.frames().get(0).event()).isEqualTo("mapping-confirmed");
        }
    }

    // ---------------------------------------------------------------- 三类事件

    @Test
    @DisplayName("三类事件都可投递，按序号严格递增")
    void threeEventTypesAreDelivered() throws Exception {
        SseReader reader = open(null);
        await().atMost(Duration.ofSeconds(15)).until(() -> channel.sinkCount() >= 1);

        channel.publish(MetricEventType.NEW_PENDING_MAPPING, "web", "待确认 1", Map.of());
        channel.publish(MetricEventType.MAPPING_CONFIRMED, "web", "确认 2", Map.of());
        channel.publish(MetricEventType.WRITEBACK_FAILED, "writeback", "写回失败 3",
                Map.of("errorCode", "MASTER_DATA_4XX"));

        await().atMost(Duration.ofSeconds(15)).until(() -> reader.frames().size() >= 3);

        List<Frame> frames = reader.frames();
        assertThat(frames.stream().map(Frame::event).toList())
                .containsExactly("new-pending-mapping", "mapping-confirmed", "writeback-failed");

        List<Long> ids = frames.stream().map(f -> Long.parseLong(f.id())).toList();
        assertThat(ids).isSorted();
        assertThat(ids.stream().distinct().count()).isEqualTo(3L);   // 三条各不相同
    }

    // ---------------------------------------------------------------- 断线重连

    @Test
    @DisplayName("断线后重连：补发断线期间的事件，已收到过的不重复投递")
    void reconnectBackfillsWithoutDuplicating() throws Exception {
        SseReader before = open(null);
        await().atMost(Duration.ofSeconds(15)).until(() -> channel.sinkCount() >= 1);

        MetricEvent seen = channel.publish(MetricEventType.NEW_PENDING_MAPPING, "web",
                "断线前那条", Map.of());
        await().atMost(Duration.ofSeconds(15)).until(() -> before.frames().size() >= 1);
        assertThat(before.frames().get(0).id()).isEqualTo(seen.lastEventId());

        // 断开：浏览器关页签/网断了
        before.close();
        long lost = channel.currentSeq();

        // 断线期间产生的事件：这个客户端当时不在，不该由它收
        MetricEvent during = channel.publish(MetricEventType.WRITEBACK_FAILED, "writeback",
                "断线期间那条", Map.of("errorCode", "TIMEOUT"));
        assertThat(during.seq()).isGreaterThan(lost);

        // 重连：带 Last-Event-ID
        SseReader after = open(seen.lastEventId());
        await().atMost(Duration.ofSeconds(15)).until(() -> !after.frames().isEmpty());

        assertThat(after.frames().stream().map(Frame::id)).containsExactly(during.lastEventId());

        // 再等一会儿，确认补发之后没有把已收到的那条又推一遍
        Thread.sleep(500);
        assertThat(after.frames()).hasSize(1);
        assertThat(after.frames().get(0).id()).isNotEqualTo(seen.lastEventId());
    }

    @Test
    @DisplayName("带引号或脏值的 Last-Event-ID 按容错处理，不掐断连接")
    void badLastEventIdIsTolerated() throws Exception {
        SseReader reader = open("\"999999\"");
        await().atMost(Duration.ofSeconds(15)).until(() -> channel.sinkCount() >= 1);

        MetricEvent published = channel.publish(MetricEventType.MAPPING_CONFIRMED, "web",
                "脏头之后照收", Map.of());
        await().atMost(Duration.ofSeconds(15)).until(() -> !reader.frames().isEmpty());

        assertThat(reader.frames().get(0).id()).isEqualTo(published.lastEventId());

        SseReader garbage = open("not-a-number");
        await().atMost(Duration.ofSeconds(15)).until(() -> channel.sinkCount() >= 2);
        channel.publish(MetricEventType.NEW_PENDING_MAPPING, "web", "脏头也照收", Map.of());
        await().atMost(Duration.ofSeconds(15)).until(() -> !garbage.frames().isEmpty());
        assertThat(garbage.frames().get(0).event()).isEqualTo("new-pending-mapping");
    }

    // ---------------------------------------------------------------- 工具

    private SseReader open(String lastEventId) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(
                URI.create(url("/api/events/stream?clientId=it"))).GET().timeout(Duration.ofSeconds(30));
        if (lastEventId != null) {
            b.header("Last-Event-ID", lastEventId);
        }
        HttpResponse<Stream<String>> resp = HttpClient.newHttpClient()
                .send(b.build(), HttpResponse.BodyHandlers.ofLines());
        assertThat(resp.statusCode()).isEqualTo(HttpStatus.OK.value());
        assertThat(resp.headers().firstValue("Content-Type")).hasValueSatisfying(
                ct -> assertThat(ct).contains("text/event-stream"));
        SseReader reader = new SseReader(resp.body());
        opened.add(reader);
        return reader;
    }

    /** 读一条 {@code text/event-stream} 流，把收齐的帧按到达顺序累积起来。 */
    private static final class SseReader implements AutoCloseable {

        private final Stream<String> lines;
        private final List<Frame> frames = new CopyOnWriteArrayList<>();
        private final Thread pump;
        private volatile boolean closed;

        SseReader(Stream<String> lines) {
            this.lines = lines;
            this.pump = new Thread(() -> {
                StringBuilder frame = new StringBuilder();
                try {
                    for (String line : (Iterable<String>) lines::iterator) {
                        if (line == null || closed) {
                            return;
                        }
                        if (line.isEmpty()) {
                            Frame f = parse(frame.toString());
                            frame.setLength(0);
                            if (f != null) {
                                frames.add(f);
                            }
                        } else {
                            frame.append(line).append('\n');
                        }
                    }
                } catch (RuntimeException e) {
                    if (!closed) {
                        frames.add(new Frame("error", "-", String.valueOf(e)));
                    }
                }
            }, "sse-reader");
            this.pump.setDaemon(true);
            this.pump.start();
        }

        List<Frame> frames() {
            return List.copyOf(frames);
        }

        @Override
        public void close() {
            closed = true;
            try {
                lines.close();
            } catch (RuntimeException ignored) {
                // 连接已经断了，关不掉也无所谓
            }
            pump.interrupt();
            try {
                pump.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static Frame parse(String block) {
            String id = null;
            String event = null;
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith("id:")) {
                    id = line.substring(3).trim();
                } else if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    data.append(line.substring(5).trim());
                }
            }
            return id == null ? null : new Frame(event, id, data.toString());
        }
    }

    private record Frame(String event, String id, String data) {
    }
}
