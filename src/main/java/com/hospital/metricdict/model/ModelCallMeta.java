package com.hospital.metricdict.model;

import com.hospital.metricdict.prompt.PromptIdentity;

import java.time.Instant;

/**
 * 一次模型调用的可审计元数据。落进待确认记录里之后，
 * 复核的人能回答三个问题：这次排序是哪个模型给的、什么时候给的、花了多久。
 *
 * <p>刻意<b>不</b>记录 api_key，也不记录 prompt 全文（prompt 全文会随列名与候选集变化，
 * 存下来等于把院内口径表复制了一份到日志里）。要复现就重放同一份入参，
 * 入参本身已经在待确认记录里。
 *
 * <p>本轮补上 {@code prompt}：模板版本 + 拼装指纹。有了它，「上周那批映射是用哪一版
 * 提示跑的」就不必再靠人回忆。仍然只有 id 与 SHA-1，没有正文。
 */
public record ModelCallMeta(
        String baseUrl,
        String model,
        Instant requestedAt,
        long latencyMs,
        int candidateCount,
        int promptChars,
        String finishReason,
        boolean authorizationSent,
        PromptIdentity prompt) {

    public ModelCallMeta {
        candidateCount = Math.max(candidateCount, 0);
        promptChars = Math.max(promptChars, 0);
        finishReason = finishReason == null ? "" : finishReason;
        prompt = prompt == null ? PromptIdentity.none() : prompt;
    }

    /** 一行式摘要，进日志与待确认详情。 */
    public String summary() {
        return "模型=%s，端点=%s，候选=%d 条，耗时=%d ms，finish=%s，凭据=%s，%s".formatted(
                model, baseUrl, candidateCount, latencyMs,
                finishReason.isEmpty() ? "未返回" : finishReason,
                authorizationSent ? "已随请求发出" : "未配置",
                prompt.summary());
    }
}