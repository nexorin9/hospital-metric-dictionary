package com.hospital.metricdict.events;

import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 常驻服务的事件通道：事件在这里产生、按序编号、分发给所有在线会话，并保留一段最近事件供断线重连补发。
 *
 * <p><b>为什么是常驻对象而不是一次性脚本的返回值</b>：口径待确认、确认结论、写回失败这三件事发生在
 * 服务进程的运行时间里，浏览器是其中一端。只要服务常驻，通道就一直有状态——当前在线几个会话、
 * 最近发过哪些事件、事件序号走到哪里——都存在这里，进程重启才清零。
 *
 * <p><b>不重复投递的判定放在服务端</b>：事件序号 {@code seq} 全局单调递增，会话只接受
 * {@code seq > 已投递序号} 的事件。客户端重连时带 {@code Last-Event-ID}，通道先补发该序号之后的
 * 最近事件，再转入实时流；补发与实时流都以同一把会话锁串行化，因此补发边界上不会漏、也不会重。
 *
 * <p>单个会话推送失败（浏览器关闭、网络断）只摘掉这个会话，不影响其他会话，也不影响业务线程。
 */
@Service
public class MetricEventChannel {

    /** 断线重连最多补发多少条最近事件。补发是给人眼看的补，不是无限回放。 */
    public static final int REPLAY_LIMIT = 200;

    private final Clock clock;
    private final AtomicLong sequence = new AtomicLong();
    private final Deque<MetricEvent> recent = new ArrayDeque<>();
    private final List<EventSink> sinks = new CopyOnWriteArrayList<>();

    public MetricEventChannel(Clock clock) {
        this.clock = clock;
    }

    /** 事件序号 -> SSE {@code id:}；同时是 {@code Last-Event-ID} 的比较基准。 */
    public long currentSeq() {
        return sequence.get();
    }

    public int sinkCount() {
        return sinks.size();
    }

    /**
     * 投递一条事件，返回带序号的完整事件。
     *
     * @param clientId 产生这条事件的院内端标识（哪次跑批、哪个窗口）；可为 {@code null}
     * @param detail   事件明细，界面点开就能看到口径编码、版本、错误码这类可核对字段
     */
    public MetricEvent publish(MetricEventType type, String clientId, String summary, Map<String, Object> detail) {
        MetricEvent event = new MetricEvent(sequence.incrementAndGet(), type, clientId, summary, detail,
                Instant.now(clock));
        synchronized (recent) {
            recent.addLast(event);
            while (recent.size() > REPLAY_LIMIT) {
                recent.removeFirst();
            }
        }
        for (EventSink sink : sinks) {
            sink.offer(event);
        }
        return event;
    }

    /**
     * 注册一个会话。若 {@code lastEventSeq} 大于 0，先补发该序号之后的最近事件。
     *
     * <p>补发与实时流都在 {@link EventSink#offer} 内部按序串行化：{@link EventSink} 内部持有
     * {@code pending} 队列与会话锁，重连首帧在锁内按序号补齐后才开始接收实时事件。
     */
    public EventSink subscribe(long lastEventSeq) {
        // 客户端自称已收到的序号不会超过本进程发过的最大序号：越界说明这个头是脏的
        // （缓存里的旧值、别的服务写错、被手工拼过）。不夹住的话，这个会话会拿一个
        // 永远达不到的游标去比对，之后所有事件都被当成「旧的」丢掉，界面就此哑掉。
        long from = Math.min(Math.max(lastEventSeq, 0L), sequence.get());
        List<MetricEvent> backlog = List.of();
        if (from > 0) {
            backlog = new ArrayList<>();
            synchronized (recent) {
                for (MetricEvent e : recent) {
                    if (e.seq() > from) {
                        backlog.add(e);
                    }
                }
            }
        }
        EventSink sink = new EventSink(backlog, from);
        sinks.add(sink);
        return sink;
    }

    public void unsubscribe(EventSink sink) {
        sinks.remove(sink);
        sink.markClosed();
    }

    /** 最近事件快照，按序号升序；供自检与运维查看，不参与推送。 */
    public List<MetricEvent> recentEvents() {
        synchronized (recent) {
            return List.copyOf(recent);
        }
    }

    /**
     * 一个在线会话（一个浏览器页签一条 {@code text/event-stream} 连接）。
     *
     * <p>{@link #offer} 允许任意线程调用：投递线程不做 IO，只入队；真正的写出由 {@link #drain}
     * 在会话锁内串行完成。这样「补发 + 实时」不会交叉乱序，也不会重复。
     */
    public final class EventSink {

        private final Deque<MetricEvent> pending = new ArrayDeque<>();
        private final Object writeLock = new Object();
        private volatile boolean closed;
        private volatile long lastDeliveredSeq;
        private volatile EventWriter writer = e -> false;

        private EventSink(List<MetricEvent> backlog, long lastEventSeq) {
            this.lastDeliveredSeq = lastEventSeq;
            // 补发队列只是排队，还没发出去；所以起点是客户端自称已收到的序号，不是补发队列的末条
            pending.addAll(backlog);
        }

        /** 挂上真正的写出动作（HTTP 侧是 SseEmitter）。 */
        public void bind(EventWriter w) {
            this.writer = w;
        }

        /** 投递线程调用：序号不大于已投递的丢弃，保证同一条不重复投递。 */
        public void offer(MetricEvent event) {
            synchronized (writeLock) {
                if (closed || event.seq() <= lastDeliveredSeq) {
                    return;
                }
                pending.addLast(event);
            }
            drain();
        }

        /** 把队列里的事件按序写出；返回本次写出的条数。 */
        public int drain() {
            int written = 0;
            synchronized (writeLock) {
                while (!closed) {
                    MetricEvent event = pending.pollFirst();
                    if (event == null) {
                        return written;
                    }
                    if (event.seq() <= lastDeliveredSeq) {
                        continue;
                    }
                    if (!writer.write(event)) {
                        // 写出失败＝这条连接已经不可用：留在队列里，重连时按 Last-Event-ID 补发
                        pending.addFirst(event);
                        return written;
                    }
                    lastDeliveredSeq = event.seq();
                    written++;
                }
            }
            return written;
        }

        /** 补发 + 实时流都空了才算追平；界面上用它判断「已同步」。 */
        public long lastDeliveredSeq() {
            return lastDeliveredSeq;
        }

        public boolean closed() {
            return closed;
        }

        void markClosed() {
            synchronized (writeLock) {
                closed = true;
            }
        }
    }

    /** 会话的实际写出动作，返回 {@code false} 表示这条连接已不可用。 */
    @FunctionalInterface
    public interface EventWriter {
        boolean write(MetricEvent event);
    }
}
