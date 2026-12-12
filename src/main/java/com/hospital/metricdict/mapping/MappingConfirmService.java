package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.events.MetricEventChannel;
import com.hospital.metricdict.events.MetricEventType;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 人工确认这条动作的落点：判重投、判冲突、顶替在册结论，并把结果推到界面上。
 *
 * <p><b>判定的先后顺序是有讲究的，先说错顺序会死在哪</b>。三条分支按
 * 「幂等键 → 插入 → 列三元组」排：
 * <ol>
 *   <li><b>先查幂等键</b>。完全相同的重投（浏览器重复提交、跑批重投、断线补发）就应当原样成功返回，
 *       这不是「版本过期」，不该被后面那条版本检查误判成冲突——否则重试机制每次重试都在给自己报错，
 *       最后逼得调用方干脆不重试。</li>
 *   <li><b>再插</b>。这一列还没有任何人在册结论时，插入是唯一合法解；并发下插不进去就落到第三步。</li>
 *   <li><b>最后看列三元组</b>。到这一步才知道列已经归别人管，这时候才轮到 {@code expectedRowVersion}
 *       说话：界面上看见的版本与库里一致才允许顶替，不一致或压根没看见（{@code null}）就是冲突。</li>
 * </ol>
 *
 * <p><b>{@code expectedRowVersion=null} 为什么不自动顶替</b>：那是「我打开这个页面时这一列还没有人确认」
 * 的意思，是一次全新确认，不是「我知道它现在是谁的，我要改」。把 null 当成无条件覆盖，
 * 两个统计员各开一个页面同时点，谁后点谁赢——界面看着像正常生效，事后查不到谁顶了谁。
 * 宁可让人重看一次当前态再点。
 *
 * <p><b>冲突不抛异常而是返回结果</b>。两个操作员抢同一条映射是常驻服务运行时间里可预期的结局，
 * 不是系统故障；冲突方需要拿到的是「现在是谁的结论」，一句异常消息带不出这个当前态。
 * 真正该抛的（未配置库、库不可用）仍然是异常。
 *
 * <p><b>事件只在真的有结论变化时推</b>：确认成功推 {@link MetricEventType#MAPPING_CONFIRMED}，
 * 冲突推 {@link MetricEventType#MAPPING_CONFLICT} 并在明细里带上当前态；
 * 幂等命中<b>不推</b>——它没有任何东西变了，推了只会把界面上的真实变化淹掉。
 */
public class MappingConfirmService {

    private final MappingConfirmationRepository repository;
    private final MetricEventChannel events;
    private final Clock clock;

    public MappingConfirmService(MappingConfirmationRepository repository, MetricEventChannel events, Clock clock) {
        if (repository == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "映射确认服务未注入确认记录库，无法受理人工确认");
        }
        this.repository = repository;
        this.events = events;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 受理一次人工确认投递。
     *
     * @param request 确认请求；{@code expectedRowVersion} 为 {@code null} 表示界面上这一列尚无在册确认
     * @return 三种结局之一：首次确认成功 / 幂等命中 / 冲突（带当前态）
     */
    public ConfirmOutcome confirm(ConfirmRequest request) {
        IdempotencyKey key = IdempotencyKey.of(request.viewName(), request.colName(),
                request.sampleFingerprint(), request.caliberCode(), request.caliberVersion());

        // ① 同一把键已在册：纯重投，原样返回在册结论，不新建、不推事件。
        Optional<MappingConfirmation> reDelivery = repository.findByIdempotencyKey(key);
        if (reDelivery.isPresent()) {
            return ConfirmOutcome.idempotentHit(reDelivery.get());
        }

        Instant now = Instant.now(clock);
        MappingConfirmation candidate = new MappingConfirmation(key, request.viewName(), request.colOrdinal(),
                request.colName(), request.sampleFingerprint(), request.caliberCode(), request.caliberVersion(),
                request.confirmedBy(), now, MappingConfirmation.INITIAL_ROW_VERSION);

        // ② 这一列还没有在册结论：插入是唯一解。并发下插不进来看第三步的结论。
        MappingConfirmationRepository.InsertOutcome outcome = repository.insertIfAbsent(candidate);
        if (outcome.inserted()) {
            return publishConfirmed(candidate);
        }
        if (outcome.sameIdempotencyKey()) {
            // 与 ① 同一个理由：键撞了就是重投，库里那条就是本次投递的结果
            return ConfirmOutcome.idempotentHit(outcome.existing());
        }

        // ③ 列三元组已归别人管。界面看见的版本说话，不一致或压根没看见就是冲突。
        MappingConfirmation current = outcome.existing();
        Integer expected = request.expectedRowVersion();
        if (expected == null || expected.longValue() != current.rowVersion()) {
            return publishConflict(current, "本列已有在册确认，本次确认不予覆盖，先到者的结论保持不变");
        }
        MappingConfirmation next = new MappingConfirmation(key, candidate.viewName(), candidate.colOrdinal(),
                candidate.colName(), candidate.sampleFingerprint(), candidate.caliberCode(),
                candidate.caliberVersion(), candidate.confirmedBy(), candidate.confirmedAt(),
                current.rowVersion());
        if (repository.compareAndSet(next, current.rowVersion())) {
            return publishConfirmed(next);
        }
        // CAS 落空：查到的这一行在读出之后、更新之前被别人推进了。再查一次拿当前态给冲突方看。
        return publishConflict(reload(current), "本列确认结果在你提交之前已被他人更新，本次确认不予覆盖");
    }

    /** 重读当前态；重读期间行已被删干净时退回上一次读到的值，不让界面拿到空。 */
    private MappingConfirmation reload(MappingConfirmation fallback) {
        return repository
                .findByTriple(fallback.viewName(), fallback.colOrdinal(), fallback.colName())
                .orElse(fallback);
    }

    // ---------------------------------------------------------------- 事件

    private ConfirmOutcome publishConfirmed(MappingConfirmation record) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("viewName", record.viewName());
        detail.put("colOrdinal", record.colOrdinal());
        detail.put("colName", record.colName());
        detail.put("idempotencyKey", record.idempotencyKey().value());
        detail.put("caliberCode", record.caliberCode());
        detail.put("caliberVersion", record.caliberVersion());
        detail.put("confirmedBy", record.confirmedBy());
        detail.put("rowVersion", record.rowVersion());
        publish(MetricEventType.MAPPING_CONFIRMED,
                record.viewName() + "#" + record.colOrdinal(),
                "「" + record.colName() + "」已确认到口径 " + record.caliberCode() + " v" + record.caliberVersion(),
                detail);
        return ConfirmOutcome.published(record);
    }

    /**
     * 冲突事件把<b>当前态</b>摊在明细里：现在归谁、什么口径、什么时刻、第几版行版本。
     * 少了 rowVersion 冲突方就没法判断自己刷新之后能不能再点。
     */
    private ConfirmOutcome publishConflict(MappingConfirmation current, String reason) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("errorCode", DictionaryErrorCode.CONFLICT.name());
        detail.put("reason", reason);
        detail.put("currentCaliberCode", current.caliberCode());
        detail.put("currentCaliberVersion", current.caliberVersion());
        detail.put("currentConfirmedBy", current.confirmedBy());
        detail.put("currentConfirmedAt", current.confirmedAt().toString());
        detail.put("currentRowVersion", current.rowVersion());
        detail.put("viewName", current.viewName());
        detail.put("colOrdinal", current.colOrdinal());
        detail.put("colName", current.colName());
        publish(MetricEventType.MAPPING_CONFLICT,
                current.viewName() + "#" + current.colOrdinal(),
                "「" + current.colName() + "」确认冲突：当前已是 " + current.confirmedBy()
                        + " 确认到 " + current.caliberCode() + " v" + current.caliberVersion(),
                detail);
        return ConfirmOutcome.conflict(current, reason);
    }

    private void publish(MetricEventType type, String clientId, String summary, Map<String, Object> detail) {
        if (events != null) {
            events.publish(type, clientId, summary, detail);
        }
    }

    // ---------------------------------------------------------------- 载体

    /**
     * 一次确认请求。
     *
     * @param expectedRowVersion 界面上看到的在册行版本；{@code null} 表示界面上这一列尚无在册确认
     */
    public record ConfirmRequest(String viewName,
                                 int colOrdinal,
                                 String colName,
                                 String sampleFingerprint,
                                 String caliberCode,
                                 int caliberVersion,
                                 String confirmedBy,
                                 Integer expectedRowVersion) {
    }

    /** 确认的三种结局。 */
    public enum Kind {
        /** 首次确认成功，或在界面明确看过当前态后顶替成功。 */
        PUBLISHED,
        /** 同一次投递的重投：命中既有幂等键，未新建记录。 */
        IDEMPOTENT_HIT,
        /** 与在册结论冲突：先到者的结论未被覆盖。 */
        CONFLICT
    }

    /**
     * 确认结局。{@code current} 恒为<b>冲突发生后库里的当前态</b>（成功时为刚写入的那条，
     * 幂等命中时为在册那条），供界面直接渲染，不必再查一次。
     */
    public record ConfirmOutcome(Kind kind, MappingConfirmation current, String errorCode, String message) {

        static ConfirmOutcome published(MappingConfirmation c) {
            return new ConfirmOutcome(Kind.PUBLISHED, c, null, "确认已生效");
        }

        static ConfirmOutcome idempotentHit(MappingConfirmation c) {
            return new ConfirmOutcome(Kind.IDEMPOTENT_HIT, c, null, "重复投递已按幂等键命中在册确认，未新建记录");
        }

        static ConfirmOutcome conflict(MappingConfirmation current, String reason) {
            return new ConfirmOutcome(Kind.CONFLICT, current,
                    DictionaryErrorCode.CONFLICT.name(), reason);
        }

        public boolean hit() {
            return kind == Kind.IDEMPOTENT_HIT;
        }

        public boolean conflicted() {
            return kind == Kind.CONFLICT;
        }
    }
}