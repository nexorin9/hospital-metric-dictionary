package com.hospital.metricdict.prompt;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提示模板的版本闸门：谁在跑哪一版、由谁改版、改了什么，都从这里说了算。
 *
 * <p>院内提示词以往是一段写在代码里的字符串常量——改一次就悄悄变了，
 * 线上出了偏差谁也说不清上周那批结果是用哪段话跑出来的。本类把它变成<b>有版本、
 * 有指纹、有 diff 的院内资产</b>：改版不是改代码常量，而是 {@code revise()} 一次，
 * 自动落一个新版本号；旧版本永远留在库里，回放时按审计行上的版本号原样取回。
 *
 * <p>当前生效版缓存在内存（{@code active}），因为每次外发都要读它；
 * 全部历史版本只在仓储里，且<b>只追加</b>。进程重启后 {@link #loadActive} 从库里
 * 取回最新一版，不依赖任何本地临时文件。
 */
public final class PromptTemplateRegistry {

    /** 字段排序系统提示的模板 id。院内自维护的那一段固定约束。 */
    public static final String FIELD_RANKING_SYSTEM = "field-ranking-system-zh";

    private final PromptTemplateRepository repository;   // 可为 null：未接存储时只在内存里管版本
    private final Map<String, PromptTemplate> active = new LinkedHashMap<>();

    public PromptTemplateRegistry() {
        this(null);
    }

    public PromptTemplateRegistry(PromptTemplateRepository repository) {
        this.repository = repository;
    }

    /** 第 1 版起一个新模板，并立即成为生效版。 */
    public PromptTemplate register(String templateId, String body) {
        PromptTemplate first = PromptTemplate.initial(templateId, body);
        store(first);
        active.put(templateId, first);
        return first;
    }

    /**
     * 改版：以当前生效版为基线生成下一版并落库。正文未变时由
     * {@link PromptTemplate#nextVersion} 拒绝，避免版本号空涨。
     */
    public PromptTemplate revise(String templateId, String newBody) {
        PromptTemplate current = current(templateId);
        PromptTemplate next = current.nextVersion(newBody);
        store(next);
        active.put(templateId, next);
        return next;
    }

    /** 当前生效版；本进程未注册过则回落到库里的最新一版，都没有才报错。 */
    public PromptTemplate current(String templateId) {
        PromptTemplate inMemory = active.get(templateId);
        if (inMemory != null) {
            return inMemory;
        }
        PromptTemplate fromStore = repository == null ? null : repository.latest(templateId);
        if (fromStore == null) {
            throw new DictionaryException(DictionaryErrorCode.PROMPT_TEMPLATE_NOT_REGISTERED,
                    "提示模板 '%s' 从未登记版本，拒绝凭空拼一份提示发出去："
                            + "提示没纳入版本管理，就无从回放「当时用的是哪一版」", templateId);
        }
        active.put(templateId, fromStore);
        return fromStore;
    }

    /** 生效版的正文，模型网关每次外发从这里取。 */
    public String currentBody(String templateId) {
        return current(templateId).body();
    }

    /** 生效版的指针，审计行写的就是它。 */
    public PromptTemplateRef currentRef(String templateId) {
        return current(templateId).ref();
    }

    /** 全部历史版本；未接存储时只有当前进程登记过的那些。 */
    public List<PromptTemplate> versions(String templateId) {
        if (repository != null) {
            return repository.listVersions(templateId);
        }
        PromptTemplate t = active.get(templateId);
        return t == null ? List.of() : List.of(t);
    }

    /**
     * 两版之间的差异视图。<b>库里没有的版本直接报错</b>，不拿当前版顶替——
     * 差异视图一旦说谎，复核人就会拿它当证据去否定真正的口径改动。
     */
    public PromptTemplateDiff diff(String templateId, int fromVersion, int toVersion) {
        if (repository == null) {
            throw new DictionaryException(DictionaryErrorCode.PROMPT_TEMPLATE_NOT_PERSISTED,
                    "未接提示模板版本表，无法出具 '%s' v%d→v%d 的差异视图", templateId, fromVersion, toVersion);
        }
        PromptTemplate from = repository.getVerified(templateId, fromVersion);
        PromptTemplate to = repository.getVerified(templateId, toVersion);
        if (from == null || to == null) {
            throw new DictionaryException(DictionaryErrorCode.PROMPT_TEMPLATE_VERSION_NOT_FOUND,
                    "提示模板 '%s' 的 v%d→v%d 中有一版在版本表中不存在（缺 %s），不出具差异视图",
                    templateId, fromVersion, toVersion,
                    from == null ? "v" + fromVersion : "v" + toVersion);
        }
        return PromptTemplateDiff.of(from, to);
    }

    /**
     * 差异视图 + 「这一改有没有换版生效」的一句话结论。
     * 排查口径漂移的人真正要回答的问题是「改提示能不能解释这次漂移」，
     * 光给一堆 +/− 行还不够。
     */
    public String explainDrift(String templateId, int fromVersion, int toVersion) {
        PromptTemplateDiff d = diff(templateId, fromVersion, toVersion);
        boolean nowActive = current(templateId).version() == toVersion;
        return d.render() + (nowActive ? "；v%d 现为生效版".formatted(toVersion) : "；v%d 尚未生效".formatted(toVersion));
    }

    private void store(PromptTemplate t) {
        if (repository != null) {
            repository.append(t, null);
        }
    }
}