package com.hospital.metricdict.messy;

/**
 * 被跳过的一条记录。
 *
 * <p>跳过的每一条都要留痕：解析层「跳过了 12 行」如果只有个数字，
 * 没人知道是空行还是错位的真数据行；这 12 行里如果恰好混着一条本来能用的口径说明，
 * 那就是实打实的信息损失。所以理由、预期字段数、实际字段数、行号一律记下来。
 *
 * @param startLine       首行行号
 * @param reason          跳过原因
 * @param detail          人可读补充（实际字段数等）
 */
public record RowSkip(int startLine, RowSkipReason reason, String detail) {

    public String describe() {
        return "第 " + startLine + " 行跳过（" + reason.label() + "）：" + detail;
    }
}