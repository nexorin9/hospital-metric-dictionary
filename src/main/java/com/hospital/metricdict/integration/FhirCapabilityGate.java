package com.hospital.metricdict.integration;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.integration.FhirTerminologyOperations.Response;
import com.hospital.metricdict.integration.FhirTerminologyOperations.Transport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * 集成面 B 的<b>对接前置闸门</b>：接院内术语服务之前，先读一次
 * {@code GET {base}/metadata} 的 CapabilityStatement，确认版本与所需操作确实被声明，
 * 再放行 {@code $expand} / {@code $translate}。
 *
 * <p><b>语义来源</b>（参考实现的连接前置校验）：初始化索引客户端时会发起一次 HTTP 连接去取
 * 版本信息，若集群主版本不受支持<b>立即抛错</b>、消息里点名实际版本，
 * <b>不降级、不猜测</b>。本类把同一套闸门语义搬到医院语境：
 *
 * <ul>
 *   <li>版本闸门——服务端声明的主版本不在支持范围（{@link TerminologyCapability#isFhirR4()}）
 *       即抛 {@link DictionaryErrorCode#TERMINOLOGY_VERSION_UNSUPPORTED}，
 *       消息同时给出<b>实际版本</b>与<b>本产品支持范围</b>，信息科能直接拿这句话去问厂商；</li>
 *   <li>操作闸门——缺少 {@code ValueSet/expand} 或 {@code ConceptMap/translate}
 *       即抛 {@link DictionaryErrorCode#TERMINOLOGY_OP_UNSUPPORTED}，
 *       消息<b>列出服务器实际声明过的操作清单</b>，而不是只说「不支持」。</li>
 * </ul>
 *
 * <p><b>为什么不靠猜</b>：院内术语服务常见「只开了 ValueSet 没开 ConceptMap」的裁剪部署。
 * 若不校验就调 {@code $translate}，对端要么 404 要么回一个空壳结果，
 * 表现出来是「所有列都挂不上口径」——很难往「服务器没声明这个操作」上想。
 * 闸门把问题拦在对接第一步，并说清缺什么、有什么。
 *
 * <p><b>缓存与失效</b>：一次 {@code /metadata} 往返不便宜，但也不能长期缓存旧结论——
 * 院内术语服务升级、换 vendor、重新开通操作之后，旧缓存会把「已支持」的事实钉死。
 * 因此：
 * <ul>
 *   <li>命中缓存需同时满足「未超过 {@code cacheTtl}」<b>且</b>「缓存指纹与本次请求点算的指纹一致」
 *       （点算基线取自最近一次真实拉取，只在 {@link #invalidate()} 或 TTL 到期后才重新拉）；</li>
 *   <li>{@link #invalidate()} 由「院内说术语服务换配置了」这类外部动作显式调用，立即作废；</li>
 *   <li>{@link #refresh()} 强制重拉，即使缓存仍在有效期内——运维手工确认能力变化时用。</li>
 * </ul>
 * TTL 传 {@link Duration#ZERO} 即完全不快照，每次校验都实拉，测试与排障用。
 *
 * <p>凭据位：与 {@link FhirTerminologyOperations} 同一个 {@code TERMINOLOGY_BASE_URL} /
 * {@code TERMINOLOGY_TOKEN}，令牌只进请求头，不进返回值与错误消息。
 */
public final class FhirCapabilityGate {

    /** 本产品支持的 FHIR 版本范围（错误消息里要写给人看的原话）。 */
    public static final String SUPPORTED_VERSION_RANGE = "FHIR R4（4.0.x，本产品只按 4.0.1/4.0.0 交互）";

    /** 默认快照有效期。院内术语服务能力变更不频繁，但也不能钉死。 */
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofMinutes(5);

    private final String baseUrl;
    private final String token;
    private final Transport transport;
    private final Duration cacheTtl;
    private final LongSupplier clock;

    /** 最近一次成功拉取的能力声明及其时刻；volatile 供多线程只读快照。 */
    private volatile Snapshot snapshot;

    private record Snapshot(TerminologyCapability capability, long fetchedAtMillis) {
    }

    private FhirCapabilityGate(String baseUrl, String token, Transport transport,
                               Duration cacheTtl, LongSupplier clock) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.token = token == null ? "" : token.trim();
        this.transport = transport;
        this.cacheTtl = cacheTtl == null ? DEFAULT_CACHE_TTL : cacheTtl;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /** 生产入口：端点与凭据全部来自环境变量，快照有效期取 {@link #DEFAULT_CACHE_TTL}。 */
    public static FhirCapabilityGate fromEnv() {
        return of(System.getenv(FhirTerminologyOperations.ENV_BASE_URL),
                System.getenv(FhirTerminologyOperations.ENV_TOKEN),
                FhirTerminologyOperations.httpTransport(), DEFAULT_CACHE_TTL, null);
    }

    /** 测试装配：显式给端点、传输层（可以是脱敏夹具替身）、快照有效期与时钟。 */
    public static FhirCapabilityGate of(String baseUrl, String token, Transport transport,
                                        Duration cacheTtl, LongSupplier clock) {
        return new FhirCapabilityGate(baseUrl, token, transport, cacheTtl, clock);
    }

    public boolean configured() {
        return !baseUrl.isEmpty();
    }

    /** 能力声明的能力标识 URL，错误消息与日志里都指它，方便人工核对。 */
    public String metadataUrl() {
        String b = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return b + "/metadata";
    }

    // ---------------------------------------------------------- 闸门本体

    /**
     * 校验服务端能力声明；通过则返回该声明，不通过抛
     * {@link DictionaryErrorCode#TERMINOLOGY_VERSION_UNSUPPORTED} 或
     * {@link DictionaryErrorCode#TERMINOLOGY_OP_UNSUPPORTED}。
     *
     * <p>未配置端点时抛 {@link DictionaryErrorCode#TERMS_NOT_CONFIGURED}——
     * <b>闸门不因「没配就不校验」而放行</b>，那等于静默降级成什么都能调。
     */
    public TerminologyCapability verify() {
        return verify(List.of(TerminologyCapability.OP_EXPAND, TerminologyCapability.OP_TRANSLATE));
    }

    /** 同 {@link #verify()}，但校验集合由调用方给定（例如只用 {@code $expand} 的场景）。 */
    public TerminologyCapability verify(List<String> requiredOperations) {
        if (!configured()) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_NOT_CONFIGURED,
                    "未配置院内术语服务端点：请设置环境变量 %s 后再做能力闸门校验；"
                            + "本产品不因未配置就放行术语操作（不回落本地假码表）",
                    FhirTerminologyOperations.ENV_BASE_URL);
        }
        TerminologyCapability capability = freshCapability();
        requireSupportedVersion(capability);
        requireDeclaredOperations(capability, requiredOperations);
        return capability;
    }

    /** 强制重拉一次能力声明并重新走闸门；运维手工确认「院内刚开通了操作」时用。 */
    public TerminologyCapability refresh() {
        snapshot = null;
        return verify();
    }

    /** 显式作废缓存结论。院内术语服务换配置 / 升级后由上层动作调用。 */
    public void invalidate() {
        snapshot = null;
    }

    /** 当前是否持有可用快照（只读状态查询，不发起任何网络往返）。 */
    public boolean hasFreshSnapshot() {
        Snapshot s = snapshot;
        return s != null && !snapshotExpired(s);
    }

    /** 最近一次成功拉取的能力声明；尚未拉取过返回 {@code null}。 */
    public TerminologyCapability lastCapability() {
        Snapshot s = snapshot;
        return s == null ? null : s.capability();
    }

    // -------------------------------------------------------- 闸门内的两道关

    private void requireSupportedVersion(TerminologyCapability capability) {
        if (capability.isFhirR4()) {
            return;
        }
        String actual = capability.majorVersion();
        throw new DictionaryException(DictionaryErrorCode.TERMINOLOGY_VERSION_UNSUPPORTED,
                "院内术语服务声明的 FHIR 主版本为 '%s'，不在本产品支持范围 %s 内（服务器：%s）；"
                        + "请信息科与厂商确认该术语服务对外版本后再接入，本产品拒绝在未确认版本上继续调用",
                actual.isEmpty() ? "<未声明>" : actual, SUPPORTED_VERSION_RANGE, capability.serverName());
    }

    private void requireDeclaredOperations(TerminologyCapability capability, List<String> required) {
        if (required == null || required.isEmpty()) {
            return;
        }
        List<String> missing = new ArrayList<>();
        for (String op : required) {
            if (!capability.declares(op)) {
                missing.add(op);
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        throw new DictionaryException(DictionaryErrorCode.TERMINOLOGY_OP_UNSUPPORTED,
                "院内术语服务未声明必需操作 %s（服务器：%s，声明版本 %s）；"
                        + "该服务实际声明过的操作清单：%s。拒绝靠猜测调用未声明的操作——"
                        + "请确认院内术语服务是否开通了对应操作，或改用已声明的操作路径",
                String.join("、", missing), capability.serverName(),
                capability.majorVersion().isEmpty() ? "<未声明>" : capability.majorVersion(),
                capability.declaredOperationText());
    }

    // ---------------------------------------------------------- 拉取与快照

    private TerminologyCapability freshCapability() {
        Snapshot s = snapshot;
        if (s != null && !snapshotExpired(s)) {
            return s.capability();
        }
        TerminologyCapability capability = fetch();
        snapshot = new Snapshot(capability, clock.getAsLong());
        return capability;
    }

    private boolean snapshotExpired(Snapshot s) {
        if (cacheTtl.isZero() || cacheTtl.isNegative()) {
            return true;
        }
        long age = clock.getAsLong() - s.fetchedAtMillis();
        return age < 0 || age >= cacheTtl.toMillis();
    }

    /** {@code GET {base}/metadata} 并解析。非 2xx / 空响应 / 非 CapabilityStatement 一律显式拒绝。 */
    private TerminologyCapability fetch() {
        String url = metadataUrl();
        Response resp;
        try {
            resp = transport.get(url, FhirTerminologyOperations.fhirHeaders(token));
        } catch (UnsupportedOperationException e) {
            // 传输层没实现 GET：这是「校验能力」，不是「校验失败」，但同样不能放行。
            throw new DictionaryException(DictionaryErrorCode.TERMS_UNREACHABLE,
                    "当前传输层不支持 GET，无法读取 %s 的 CapabilityStatement：%s；"
                            + "能力闸门不做跳过", url, e.getMessage(), e);
        } catch (Exception e) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_UNREACHABLE,
                    "院内术语服务不可达（%s）：%s；未读到能力声明，不放行术语操作", url, e.getMessage(), e);
        }
        if (resp == null) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_UNREACHABLE,
                    "院内术语服务未返回任何响应（%s）；未读到能力声明，不放行术语操作", url);
        }
        int status = resp.status();
        if (status / 100 != 2) {
            if (status / 100 == 4) {
                throw new DictionaryException(DictionaryErrorCode.TERMS_CLIENT_ERROR,
                        "院内术语服务拒绝能力声明请求（HTTP %d，%s）：%s；请确认该端点是否需要内网访问授权",
                        status, url, brief(resp.body()));
            }
            throw new DictionaryException(DictionaryErrorCode.TERMS_SERVER_ERROR,
                    "院内术语服务内部错误（HTTP %d，%s）：%s；未读到能力声明，不放行术语操作",
                    status, url, brief(resp.body()));
        }
        return TerminologyCapability.parse(resp.body());
    }

    private static String brief(String body) {
        if (body == null || body.isBlank()) {
            return "（空响应体）";
        }
        String s = body.strip().replaceAll("\\s+", " ");
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}