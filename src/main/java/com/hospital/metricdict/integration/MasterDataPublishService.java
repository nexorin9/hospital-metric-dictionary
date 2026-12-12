package com.hospital.metricdict.integration;

import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditEntry;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.caliber.CaliberWorkflowService;
import com.hospital.metricdict.caliber.TransitionInitiator;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.List;

/**
 * 发布动作的<b>唯一</b>编排点：人工确认之后，口径能不能变成「已发布」，
 * 完全取决于院内主数据有没有真的收下这次写回。
 *
 * <p>顺序不可颠倒：
 *
 * <pre>
 *   校验字段规范（缺一不发请求）
 *        ↓
 *   校验本地当前态必须是「待确认」（否则先拦下，别把请求发出去再发现状态不对）
 *        ↓
 *   端点 1 映射元素 PUT → 端点 2 字段语义 POST → 端点 3 口径版本 POST
 *        ↓ 任一非 2xx
 *   进重放队列入口 + 抛可读错误码；本地状态<b>保持待确认</b>、不写发布审计行
 *        ↓ 全部 2xx
 *   才调 CaliberWorkflowService 置「已发布」，审计行由状态机统一落
 * </pre>
 *
 * <p><b>异常路径绝不提前推进状态</b>：写回失败时口径留在「待确认」，
 * 界面上是「写回未成功，口径保持待确认」+ 一个待重放条目，
 * 而不是先显示已发布、等下游报表取不到数再回头查。
 */
public final class MasterDataPublishService {

    private final MasterDataWriteBackClient client;
    private final CaliberWorkflowService workflow;
    private final WriteBackReplayQueue replayQueue;

    public MasterDataPublishService(MasterDataWriteBackClient client,
                                    CaliberWorkflowService workflow,
                                    WriteBackReplayQueue replayQueue) {
        if (client == null || workflow == null) {
            throw new DictionaryException(DictionaryErrorCode.DICT_NOT_CONFIGURED,
                    "发布服务缺少主数据客户端或状态推进服务注入，拒绝启动");
        }
        this.client = client;
        this.workflow = workflow;
        this.replayQueue = replayQueue == null ? new WriteBackReplayQueue() : replayQueue;
    }

    /**
     * 发布结果。
     *
     * @param published    本地口径是否已置「已发布」
     * @param statusText   界面上的状态文案
     * @param steps        逐端点结果，任一失败即停在那一端
     * @param replayed     是否进了重放队列入口
     * @param pendingWrite 失败时的待重放条目（成功时为 null）
     */
    public record PublishOutcome(boolean published, String statusText, List<WriteBackResult> steps,
                                 boolean replayed, WriteBackReplayQueue.PendingWriteBack pendingWrite) {

        public PublishOutcome {
            steps = List.copyOf(steps);
        }

        public String errorCode() {
            return steps.stream().filter(s -> !s.ok()).map(WriteBackResult::errorCode).findFirst().orElse("");
        }
    }

    /**
     * 发布一条已人工确认的口径。
     *
     * @param initiator 发起方；非人工确认路径被状态机拦下（在写回之前就拦）
     * @param operator  操作人，写入审计行
     */
    public PublishOutcome publish(PublishCommand command,
                                  TransitionInitiator initiator,
                                  String operator,
                                  String basisKind,
                                  String basisRaw) {
        // 1) 字段规范：缺一不发请求，也不碰本地状态
        command.requireComplete();

        // 2) 本地必须停在「待确认」才允许发这次写回
        Caliber current = workflow.findCaliber(command.caliberCode(), command.version());
        if (current.status() != CaliberStatus.PENDING_CONFIRM) {
            throw new DictionaryException(DictionaryErrorCode.ILLEGAL_TRANSITION,
                    "口径 '%s' 第 %d 版当前为「%s」，不在「待确认」，拒绝发起写回；"
                            + "先回到待确认再发布，避免把一次写回打在错误的状态上",
                    command.caliberCode(), command.version(), current.status().zh());
        }
        if (initiator != TransitionInitiator.HUMAN_CONFIRM) {
            throw new DictionaryException(DictionaryErrorCode.NON_HUMAN_TRANSITION_REJECTED,
                    "写回院内主数据属真实业务状态变更，只接受人工确认路径发起；"
                            + "发起方为 %s，口径保持「待确认」", initiator);
        }

        // 3~5) 三个写回端点，失败即停在那一端（executeWriteBack 不抛错、不入队，由调用方处置）
        List<WriteBackResult> steps = executeWriteBack(command);
        for (WriteBackResult r : steps) {
            if (!r.ok()) {
                return fail(command, steps);
            }
        }

        // 6) 全部写回成功，才允许本地置已发布（审计由状态机先写后改）
        CaliberAuditEntry entry = workflow.setStatus(command.caliberCode(), command.version(),
                CaliberStatus.PUBLISHED, initiator, operator, basisKind, basisRaw);
        return new PublishOutcome(true,
                "已写回院内主数据并置为「已发布」（审计行 %d）".formatted(entry.auditId()),
                steps, false, null);
    }

    /**
     * 按固定顺序把三个写回端点打一遍，<b>遇错即停但不抛错、不入队</b>。
     *
     * <p>发布与重放走的是同一条代码路径，这一点是刻意的：当初发布的顺序是
     * 映射元素 → 字段语义 → 口径版本，重放就必须还是这个顺序。若重放另写一套，
     * 两边的行为迟早会漂移，而漂移会表现成「重放成功了，口径版本却没落地」。
     * 入队、置已发布都留在调用方，因为两者的失败处置不同：发布失败要抛可读错误码，
     * 重放失败要继续挂在队列里等人看。
     */
    private List<WriteBackResult> executeWriteBack(PublishCommand command) {
        List<WriteBackResult> steps = new java.util.ArrayList<>();
        // 端点 1：映射元素逐条挂载
        for (PublishCommand.MappingElement m : command.mappings()) {
            WriteBackResult r = client.putMapping(command, m);
            steps.add(r);
            if (!r.ok()) {
                return steps;
            }
        }
        // 端点 2：字段语义
        WriteBackResult semantics = client.postFieldSemantics(command);
        steps.add(semantics);
        if (!semantics.ok()) {
            return steps;
        }
        // 端点 3：口径版本——这一步成功才算整条写回成功
        WriteBackResult version = client.postCaliberVersion(command);
        steps.add(version);
        return steps;
    }

    /**
     * 重放一笔失败的写回。<b>重放的是当初那次确认动作的再投递，不是新的确认</b>：
     *
     * <ul>
     *   <li>请求体从队列里 {@code command_json} 还原，原确认人、原确认时间、原幂等键原样带上——
     *       对端看到的仍是统计员按下确认那一刻的那笔写回；</li>
     *   <li>成功后置「已发布」时，操作人写<b>原确认人</b>，并注明是写回重放，
     *       不另写一条映射确认审计：业务上只发生过一次确认，多写一条只会让人
     *       误以为统计员确认了两遍；</li>
     *   <li>已升级为 {@code needs_human} 的条目直接拒绝重试且<b>一个请求都不发</b>——
     *       连着失败到上限说明原因不是「服务恰好在重启」，自动重投只会继续浪费；</li>
     *   <li>重放仍失败不抛错，而是把这次尝试记进队列后返回：失败本身就是条目状态的一部分，
     *       界面上要看到的是「第几次、报了什么」，不是一句报错弹窗。</li>
     * </ul>
     *
     * @return 重放后的口径状态与队列条目
     */
    public PublishOutcome retry(String caliberCode, int version) {
        WriteBackReplayQueue.PendingWriteBack entry = replayQueue.pending(caliberCode, version)
                .orElseThrow(() -> new DictionaryException(DictionaryErrorCode.DICT_REPLAY_NOT_FOUND,
                        "口径 '%s' 第 %d 版在待重放队列中没有未完成条目，本次未发起任何请求；"
                                + "若该条目已重放成功则无需再试，若从未发布过请走正常发布流程",
                        caliberCode, version));

        if (entry.needsHuman()) {
            throw new DictionaryException(DictionaryErrorCode.DICT_REPLAY_NEEDS_HUMAN,
                    "口径 '%s' 第 %d 版的待重放条目已连续失败 %d 次（上限 %d），自动重试已停止，本次未发起任何请求；"
                            + "请先看这几次各自报了什么，处理完再重新发起一次发布",
                    caliberCode, version, entry.attempts(), entry.maxAttempts());
        }

        PublishCommand command = entry.command();

        // 本地状态必须仍在「待确认」：人工回退过的口径不该被一条旧条目重新推上去
        Caliber current = workflow.findCaliber(caliberCode, version);
        if (current.status() != CaliberStatus.PENDING_CONFIRM) {
            throw new DictionaryException(DictionaryErrorCode.ILLEGAL_TRANSITION,
                    "口径 '%s' 第 %d 版当前为「%s」，不在「待确认」，本次未发起任何请求；"
                            + "该口径在登记这条重放条目之后被人动过，先核对状态再决定是否重放",
                    caliberCode, version, current.status().zh());
        }

        List<WriteBackResult> steps = executeWriteBack(command);
        WriteBackResult failed = steps.stream().filter(s -> !s.ok()).findFirst().orElse(null);

        if (failed != null) {
            WriteBackReplayQueue.PendingWriteBack advanced =
                    replayQueue.recordAttempt(entry, failed);
            WriteBackReplayQueue.PendingWriteBack now = advanced != null ? advanced : entry;
            String tail = now.needsHuman()
                    ? "已达重试上限并停止自动重试，须人工处理后重新发起发布"
                    : "可再次重放（剩余自动尝试 %d 次）".formatted(Math.max(0, now.maxAttempts() - now.attempts()));
            return new PublishOutcome(false,
                    "重放仍失败：%s；口径 '%s' 第 %d 版保持「%s」，%s"
                            .formatted(failed.errorCode(), caliberCode, version,
                                    CaliberStatus.PENDING_CONFIRM.zh(), tail),
                    steps, true, now);
        }

        // 三步全成：先把这次成功也记进尝试痕迹，再结清条目
        WriteBackResult last = steps.get(steps.size() - 1);
        WriteBackReplayQueue.PendingWriteBack advanced = replayQueue.recordAttempt(entry, last);
        WriteBackReplayQueue.PendingWriteBack settled = replayQueue.markResolved(
                advanced != null ? advanced : entry);

        CaliberAuditEntry auditEntry = workflow.setStatus(caliberCode, version,
                CaliberStatus.PUBLISHED, TransitionInitiator.HUMAN_CONFIRM,
                entry.confirmedBy(), BasisDigest.KIND_MANUAL_NOTE,
                "写回重放：原确认人 %s 于 %s 确认，本次为同一确认动作的再投递（幂等键 %s）"
                        .formatted(entry.confirmedBy(), entry.confirmedAt(), entry.idempotencyKey()));

        return new PublishOutcome(true,
                "重放成功，口径已置为「已发布」（沿用原确认人 %s、原确认时间 %s；审计行 %d）"
                        .formatted(entry.confirmedBy(), entry.confirmedAt(), auditEntry.auditId()),
                steps, true, settled != null ? settled : entry);
    }

    /**
     * 失败路径：抛可读错误码，本地状态保持待确认（此方法内不做任何状态推进）。
     *
     * <p><b>不是所有失败都进重放队列</b>：4xx / 5xx / 连不通是服务侧或字段侧的问题，
     * 登记下来等人工判断重放时机；而 {@link DictionaryErrorCode#DICT_NOT_CONFIGURED}
     * 是本机配置缺陷（端点环境变量没设），原样重放一百次也还是连不上，
     * 塞进队列只会让人误以为「等一会儿就会自己好」。这种直接告诉人先去接上主数据服务。
     */
    private PublishOutcome fail(PublishCommand command, List<WriteBackResult> steps) {
        WriteBackResult failed = steps.stream().filter(s -> !s.ok()).findFirst().orElseThrow();
        boolean enqueueable = !DictionaryErrorCode.DICT_NOT_CONFIGURED.name().equals(failed.errorCode());
        WriteBackReplayQueue.PendingWriteBack pending = enqueueable ? replayQueue.enqueue(command, failed) : null;
        // 消息在这里先渲染好再交给 DictionaryException：对端响应体可能含 % 字符，
        // 若把它当作格式模板传进去，真正的失败原因反而会被格式异常顶掉。
        String tail = pending == null
                ? "口径 '%s' 第 %d 版保持「%s」，未登记重放——先补好配置再重新发起发布"
                .formatted(command.caliberCode(), command.version(), CaliberStatus.PENDING_CONFIRM.zh())
                : "口径 '%s' 第 %d 版保持「%s」，已登记待重放（登记时刻 %s），重放前请先处理该原因"
                .formatted(command.caliberCode(), command.version(), CaliberStatus.PENDING_CONFIRM.zh(),
                        pending.enqueuedAt());
        String detail = "%s；%s".formatted(failed.message(), tail);
        throw new DictionaryException(DictionaryErrorCode.valueOf(failed.errorCode()), detail);
    }

    public WriteBackReplayQueue replayQueue() {
        return replayQueue;
    }
}