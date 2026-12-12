package com.hospital.metricdict.integration;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 写回失败的重放队列：登记「这笔投递还欠着院内主数据一笔」，
 * 并按<b>原确认人 + 原确认时间 + 原幂等键</b>把它原封不动地重发出去。
 *
 * <p><b>重放不是一次新的确认</b>。当初统计员在待确认页上点下的那一下，才是业务上的确认动作；
 * 队列里存着的只是一次投递失败。系统重启、统计员下班、主数据服务维护到半夜——
 * 这些都不该让「谁在什么时候确认的」这件事变模糊。所以重放时：原确认人不换、
 * 原确认时间不换、原幂等键不换，也<b>不再写一条新的映射确认审计</b>。
 * 一笔投递失败再成功，业务上只发生过一次确认。
 *
 * <p><b>为什么要有重试上限</b>。对端 4xx/5xx 连着来时，无限重试只会把一件根本不该自动解决的事
 * 伪装成一件「系统正在处理」的事：队列里躺着一个永远在转的条目，人反而不再看它。
 * 所以连续失败达上限就把条目标成 {@code needs_human} 并<b>停止自动重试</b>——
 * 队列的作用是提醒人还欠着一笔，不是替人把这笔账一直挂着。
 *
 * <p><b>两种装配</b>：
 * <ul>
 *   <li>{@code new WriteBackReplayQueue()}：纯内存。未配置院内字典库时仍能跑，
 *       但重启即丢——本轮只在单进程内做失败演练时用；</li>
 *   <li>{@code new WriteBackReplayQueue(repository)}：落库。生产路径，未完成条目跨重启可见。</li>
 * </ul>
 * 两种装配共用同一套对外方法，调用方（发布服务、界面）不需要知道自己拿的是哪一种。
 */
public final class WriteBackReplayQueue {

    /** 队列条目状态：待重放 / 已重放成功。 */
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RESOLVED = "RESOLVED";

    /** 默认重试上限：首次投递算第 1 次，之后最多自动重投 2 次，共 3 次尝试。 */
    public static final int DEFAULT_MAX_ATTEMPTS = 3;

    /** 响应摘要入库前的长度上限。对端回一整页 HTML 错误页时不能把队列表格撑爆。 */
    public static final int DIGEST_MAX = 1024;

    /** 尝试痕迹里单条摘要的长度上限；总长另受 {@code attempt_log} 列宽约束。 */
    private static final int LOG_DIGEST_MAX = 240;

    private static final String LOG_SEP = "\n";

    // ---------------------------------------------------------------- 条目

    /**
     * 一条待重放投递。
     *
     * @param replayId        队列内序号（内存模式下为进程内自增，落库后为主键）
     * @param idempotencyKey  这笔投递的幂等键；<b>一把键 = 一笔投递</b>
     * @param responseDigest  对端响应摘要（已折叠空白并截断）
     * @param commandJson     登记时的发布命令全量；重放据此还原，不会去重新问人
     * @param confirmedBy     <b>原</b>确认人，重放时原样复用
     * @param confirmedAt     <b>原</b>确认时间，重放时原样复用
     * @param enqueuedAt      首次失败（登记）时刻
     * @param attempts        已尝试次数，含首次那一次失败
     * @param attemptLog      全部尝试痕迹，逐条一行：时刻/第几次/错误码/HTTP 码/摘要
     * @param needsHuman      连续失败达上限，已停止自动重试
     * @param resolved        重放成功（条目保留，便于核对这笔投递最终落没落地）
     * @param rowVersion      乐观锁版本，单调递增
     */
    public record PendingWriteBack(long replayId,
                                   String idempotencyKey,
                                   String caliberCode,
                                   int version,
                                   String endpoint,
                                   String errorCode,
                                   String responseDigest,
                                   String commandJson,
                                   String confirmedBy,
                                   Instant confirmedAt,
                                   Instant enqueuedAt,
                                   Instant lastAttemptAt,
                                   int attempts,
                                   int maxAttempts,
                                   List<String> attemptLog,
                                   boolean needsHuman,
                                   boolean resolved,
                                   long rowVersion) {

        public PendingWriteBack {
            attemptLog = List.copyOf(attemptLog);
        }

        /** 还原出当初那次发布命令：重放复用原确认人、原确认时间、原幂等键的来源就在这里。 */
        public PublishCommand command() {
            return PublishCommandCodec.decode(commandJson);
        }

        /** 是否还能自动重试：未完成、未升级、且还没试够上限。 */
        public boolean retryable() {
            return !resolved && !needsHuman && attempts < maxAttempts;
        }

        public String stateText() {
            if (resolved) {
                return "已重放成功";
            }
            if (needsHuman) {
                return "连续失败达上限，待人工处理";
            }
            return "待重放（第 %d/%d 次尝试）".formatted(attempts, maxAttempts);
        }

        public PendingWriteBack withReplayId(long id) {
            return new PendingWriteBack(id, idempotencyKey, caliberCode, version, endpoint, errorCode,
                    responseDigest, commandJson, confirmedBy, confirmedAt, enqueuedAt, lastAttemptAt,
                    attempts, maxAttempts, attemptLog, needsHuman, resolved, rowVersion);
        }

        public PendingWriteBack withRowVersion(long v) {
            return new PendingWriteBack(replayId, idempotencyKey, caliberCode, version, endpoint, errorCode,
                    responseDigest, commandJson, confirmedBy, confirmedAt, enqueuedAt, lastAttemptAt,
                    attempts, maxAttempts, attemptLog, needsHuman, resolved, v);
        }

        /** 一次尝试之后的新状态：失败码与摘要换成最新一次，尝试次数 +1，痕迹追加一行。 */
        public PendingWriteBack afterAttempt(WriteBackResult result, Instant at) {
            List<String> log = new ArrayList<>(attemptLog);
            log.add(attemptLine(attempts + 1, at, result));
            return new PendingWriteBack(replayId, idempotencyKey, caliberCode, version,
                    result.endpoint(), result.errorCode(),
                    PublishCommandCodec.digest(result.message(), DIGEST_MAX),
                    commandJson, confirmedBy, confirmedAt, enqueuedAt, at,
                    attempts + 1, maxAttempts, trim(log), attempts + 1 >= maxAttempts,
                    resolved, rowVersion);
        }

        public PendingWriteBack markedResolved() {
            return new PendingWriteBack(replayId, idempotencyKey, caliberCode, version, endpoint,
                    errorCode, responseDigest, commandJson, confirmedBy, confirmedAt, enqueuedAt,
                    lastAttemptAt, attempts, maxAttempts, attemptLog, false, true, rowVersion);
        }

        /** 尝试痕迹总长受限：宁可少留最老的一行，也不能把这一行写不进库里。 */
        private static List<String> trim(List<String> log) {
            List<String> kept = new ArrayList<>(log);
            while (kept.size() > 1 && String.join(LOG_SEP, kept).length() > 3600) {
                kept.remove(0);
            }
            return kept;
        }
    }

    static String attemptLine(int nth, Instant at, WriteBackResult r) {
        String digest = PublishCommandCodec.digest(r.message(), LOG_DIGEST_MAX);
        return "%s | 第 %d 次 | %s | HTTP %d | %s"
                .formatted(at, nth, r.errorCode(), r.httpStatus(), digest);
    }

    static String encodeAttemptLog(List<String> log) {
        return String.join(LOG_SEP, log);
    }

    static List<String> decodeAttemptLog(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.asList(raw.split("\\R"));
    }

    // ---------------------------------------------------------------- 装配

    private final WriteBackReplayQueueRepository repository;
    private final List<PendingWriteBack> memory = new CopyOnWriteArrayList<>();
    private final AtomicLong sequence = new AtomicLong();

    /** 纯内存装配：未接院内字典库时的单进程失败演练用。 */
    public WriteBackReplayQueue() {
        this(null);
    }

    /** 落库装配：生产路径，未完成条目跨服务重启可见。 */
    public WriteBackReplayQueue(WriteBackReplayQueueRepository repository) {
        this.repository = repository;
    }

    /** 是否落库。界面据此决定要不要提示「本条目重启后仍可见」。 */
    public boolean durable() {
        return repository != null;
    }

    // ---------------------------------------------------------------- 登记

    /**
     * 登记一条待重放投递。<b>同一把幂等键重复登记返回库里那条，不新增也不刷高 attempts</b>——
     * 手滑点两次「发布」不该让「失败几次」这个计数变成 2。
     *
     * @param maxAttempts 重试上限；{@code <=0} 用默认
     */
    public PendingWriteBack enqueue(PublishCommand command, WriteBackResult result) {
        return enqueue(command, result, DEFAULT_MAX_ATTEMPTS);
    }

    public PendingWriteBack enqueue(PublishCommand command, WriteBackResult result, int maxAttempts) {
        command.requireComplete();
        Instant now = Instant.now();
        int cap = maxAttempts <= 0 ? DEFAULT_MAX_ATTEMPTS : maxAttempts;
        String key = command.idempotencyKeyOrEmpty();
        String digest = PublishCommandCodec.digest(result.message(), DIGEST_MAX);
        String json = PublishCommandCodec.encode(command);

        if (repository != null) {
            PendingWriteBack candidate = new PendingWriteBack(0L, key, command.caliberCode(),
                    command.version(), result.endpoint(), result.errorCode(), digest, json,
                    command.confirmer(), command.confirmedAt(), now, now,
                    1, cap, List.of(attemptLine(1, now, result)), 1 >= cap, false, 1L);
            WriteBackReplayQueueRepository.InsertOutcome outcome = repository.enqueue(candidate);
            return outcome.entry();
        }

        if (!key.isEmpty()) {
            Optional<PendingWriteBack> same = memory.stream()
                    .filter(p -> key.equals(p.idempotencyKey())).findFirst();
            if (same.isPresent()) {
                return same.get();
            }
        }
        PendingWriteBack entry = new PendingWriteBack(sequence.incrementAndGet(), key,
                command.caliberCode(), command.version(), result.endpoint(), result.errorCode(),
                digest, json, command.confirmer(), command.confirmedAt(), now, now,
                1, cap, List.of(attemptLine(1, now, result)), 1 >= cap, false, 1L);
        memory.add(entry);
        return entry;
    }

    // ---------------------------------------------------------------- 推进

    /**
     * 记一次重试尝试。<b>连同错误码、响应摘要、尝试痕迹一起推进</b>，
     * 不允许出现「错误码已经变了、尝试次数还没涨」的中间态——那种行会让界面显示
     * 一个自相矛盾的失败次数，而失败次数正是判断该不该交给人工的依据。
     *
     * @return 推进后的条目；CAS 没命中返回 {@code null}（同时已有人推进过，调用方应重新读）
     */
    public PendingWriteBack recordAttempt(PendingWriteBack entry, WriteBackResult result) {
        PendingWriteBack next = entry.afterAttempt(result, Instant.now());
        if (repository != null) {
            boolean ok = repository.compareAndSet(next, entry.rowVersion());
            return ok ? next.withRowVersion(entry.rowVersion() + 1) : null;
        }
        boolean replaced = memory.removeIf(p -> p.replayId() == entry.replayId());
        if (replaced) {
            memory.add(next.withRowVersion(entry.rowVersion() + 1));
        }
        return replaced ? next.withRowVersion(entry.rowVersion() + 1) : null;
    }

    /** 重放成功后把条目结清。条目本身保留：核对「这笔投递最终落没落地」要用它。 */
    public PendingWriteBack markResolved(PendingWriteBack entry) {
        PendingWriteBack done = entry.markedResolved();
        if (repository != null) {
            boolean ok = repository.compareAndSet(done, entry.rowVersion());
            return ok ? done.withRowVersion(entry.rowVersion() + 1) : null;
        }
        boolean replaced = memory.removeIf(p -> p.replayId() == entry.replayId());
        if (replaced) {
            memory.add(done.withRowVersion(entry.rowVersion() + 1));
        }
        return replaced ? done.withRowVersion(entry.rowVersion() + 1) : null;
    }

    /**
     * 取该口径版本<b>未完成</b>的条目。已重放成功的取不到——重放它没有业务含义，
     * 界面也不该给人一个「再点一次重放」的按钮。
     */
    public Optional<PendingWriteBack> pending(String caliberCode, int version) {
        if (repository != null) {
            return repository.findPending(caliberCode, version);
        }
        return memory.stream()
                .filter(p -> !p.resolved()
                        && p.caliberCode().equals(caliberCode)
                        && p.version() == version)
                .findFirst();
    }

    /** 未完成条目数。 */
    public int size() {
        if (repository != null) {
            return repository.countPending();
        }
        return (int) memory.stream().filter(p -> !p.resolved()).count();
    }

    /** 登记过的条目总数（含已重放成功），用来对比「登记了几笔」和「还欠几笔」。 */
    public long totalEnqueued() {
        if (repository != null) {
            return repository.findAll().size();
        }
        return memory.size();
    }

    /**
     * 该口径版本名下的条目（含已重放成功），按登记先后。
     *
     * <p>两种装配口径一致：内存装配早期版本把已重放成功的条目滤掉了，
     * 落库装配却留着，界面换个装配方式就会发现「重放成功后这一列忽然空了」，
     * 像是这笔投递从来没发生过。核对「这笔投递最终落没落地」用得到的条目，不能只看未完成。
     */
    public List<PendingWriteBack> byCaliber(String caliberCode) {
        if (repository != null) {
            return repository.findAll().stream()
                    .filter(p -> p.caliberCode().equals(caliberCode))
                    .toList();
        }
        return memory.stream()
                .filter(p -> p.caliberCode().equals(caliberCode))
                .toList();
    }

    /** 全量条目，按登记先后；重启后界面靠它把「还欠着的账」重新显示出来。 */
    public List<PendingWriteBack> all() {
        if (repository != null) {
            return repository.findAll();
        }
        return List.copyOf(memory);
    }

    /** 已升级为需要人工的条目数；界面用它做醒目标记。 */
    public long needsHumanCount() {
        return all().stream().filter(PendingWriteBack::needsHuman).count();
    }

    /** 清空队列。仅供测试夹具使用。 */
    public void clear() {
        memory.clear();
    }

    /** 建表。落库装配时由装配代码调一次；内存装配是空操作。 */
    public void initSchema() {
        if (repository != null) {
            repository.initSchema();
        }
    }

    /** 内部用：落库队列的可写句柄，供装配层做扩展查询；内存装配报明确错。 */
    public Optional<WriteBackReplayQueueRepository> repository() {
        if (repository == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "当前重放队列为内存装配，未接院内字典库，无法执行落库侧查询");
        }
        return Optional.of(repository);
    }
}
