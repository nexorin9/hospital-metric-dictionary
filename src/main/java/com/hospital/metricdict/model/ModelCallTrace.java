package com.hospital.metricdict.model;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.prompt.PromptIdentity;

/**
 * 一条审计行的<b>可回放身份</b>：是哪一列（映射 id）、落到哪个口径、以及当时用的哪一版提示。
 *
 * <p>把三样东西打成一个整体，是因为它们本来就是一次决策的三个侧面：
 * 审计表里如果只有 {@code view_name + col_ordinal}，信息科问「这个口径
 * {@code JZ-014} 到底被哪些列抢过」时就得回表自己拼三元组；
 * 如果只有 {@code caliber_code}，又答不出「同一列前后两次结论不同」。
 * 落成一行，回放时一条 SQL 就能把这条链子拉出来。
 *
 * <p>本类<b>不含任何提示正文</b>。提示身份只以 {@link PromptIdentity} 的形式存在，
 * 即模板 id / 版本号 / 两个 SHA-1 指纹。审计行做全文检索时，
 * 院内那一段系统提示里的任何一个汉字都搜不到——这是本轮验收的硬要求。
 */
public record ModelCallTrace(String mappingId, String caliberCode, PromptIdentity prompt) {

    public ModelCallTrace {
        if (mappingId == null || mappingId.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "模型调用审计缺少映射 id（列三元组 view#序号#列名），无法回放到具体某一列");
        }
        caliberCode = caliberCode == null ? "" : caliberCode;
        prompt = prompt == null ? PromptIdentity.none() : prompt;
    }

    /**
     * 未落到任何口径时的痕迹（候选集为空、或模型一次都没给出可用候选）。
     * 这类行照样要留——「这一列压根没匹配上口径」本身就是缺口清单的一行。
     */
    public static ModelCallTrace unmapped(String mappingId, PromptIdentity prompt) {
        return new ModelCallTrace(mappingId, "", prompt);
    }

    /** 该痕迹是否挂到了某个口径编码上。 */
    public boolean hasCaliber() {
        return !caliberCode.isBlank();
    }

    /** 审计行搜索用的文本扩展项：只含 id、口径码与指纹，不含提示正文。 */
    public String allText() {
        return String.join("|", mappingId, caliberCode, prompt.template().templateId(),
                String.valueOf(prompt.template().version()), prompt.template().fingerprint(),
                prompt.promptDigest());
    }

    public String summary() {
        return "映射=%s 口径=%s %s".formatted(mappingId,
                hasCaliber() ? caliberCode : "（未落口径）", prompt.summary());
    }
}