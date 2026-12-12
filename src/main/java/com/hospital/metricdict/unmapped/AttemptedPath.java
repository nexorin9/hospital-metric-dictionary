package com.hospital.metricdict.unmapped;

import com.hospital.metricdict.mapping.MatchPath;

/**
 * 一条匹配路径在本列上的尝试痕迹：本轮跑了没有、最高分多少、卡在哪个阈值上。
 *
 * <p>存在的意义是「可复盘」：清单只写「挂不上」时，信息科无法判断是没跑这条路径、
 * 还是跑了没过阈值、还是对端挂了。有了本记录，科室自己就能把活分头领走。
 *
 * <p>不变量：
 * <ul>
 *   <li>{@code attempted == false} 时 {@code bestConfidence} 为 0 且 {@code failureCode} 为 null——
 *       没跑的路径不算失败，不许拿它凑一条失败原因。</li>
 *   <li>{@code failureCode == null} 表示该路径已尝试且本路径通过，无需在清单里报失败。</li>
 *   <li>尝试过的路径其最高分必须 {@code < threshold}，否则它就是「过了阈值」而不是失败。</li>
 * </ul>
 */
public record AttemptedPath(MatchPath path, boolean attempted, double threshold,
                            double bestConfidence, MatchFailureCode failureCode) {

    public AttemptedPath {
        if (path == null) {
            throw new IllegalArgumentException("匹配路径不得为空");
        }
        if (!attempted) {
            bestConfidence = 0.0;
            failureCode = null;
        } else if (failureCode == null && bestConfidence < threshold) {
            throw new IllegalArgumentException("尝试过的路径若未给出失败原因，其最高分须已达阈值：" + path);
        }
    }

    /** 该路径本轮未跑（例：模型路径本轮不评分）。 */
    public static AttemptedPath notTried(MatchPath path, double threshold) {
        return new AttemptedPath(path, false, threshold, 0.0, null);
    }

    /** 该路径跑了并通过（最高分已达阈值）。 */
    public static AttemptedPath passed(MatchPath path, double threshold, double bestConfidence) {
        return new AttemptedPath(path, true, threshold, bestConfidence, null);
    }

    /** 该路径跑了但卡住，原因码必填。 */
    public static AttemptedPath failed(MatchPath path, double threshold, double bestConfidence,
                                       MatchFailureCode code) {
        if (code == null) {
            throw new IllegalArgumentException("失败的匹配路径必须给出原因码：" + path);
        }
        return new AttemptedPath(path, true, threshold, bestConfidence, code);
    }

    /** 展示用：例如「精确 0.95（未跑）」/「模式 0.42<0.55：命中但低于该路径置信度阈值」。 */
    public String trace() {
        if (!attempted) {
            return path.zh() + " 未跑";
        }
        if (failureCode == null) {
            return String.format("%s %.2f≥%.2f 通过", path.zh(), bestConfidence, threshold);
        }
        return String.format("%s %.2f<%.2f %s", path.zh(), bestConfidence, threshold, failureCode.zh());
    }
}