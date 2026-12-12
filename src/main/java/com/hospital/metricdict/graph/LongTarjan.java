package com.hospital.metricdict.graph;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;

/**
 * 强连通分量（Tarjan）的 long 键变体，逐行移植自参考实现的
 * {@code com.b2international.commons.graph.LongTarjan}（Apache-2.0），
 * 见 {@code spec.md} → {@code ## 8. 开源对照}「依赖环检测与影响切分」一行。
 *
 * <p><b>移植取舍</b>：参考实现依赖 Eclipse Collections 的 primitive 集合
 * （{@code PrimitiveMaps}/{@code PrimitiveLists}/{@code PrimitiveSets}），
 * 本项目 classpath 上没有这套库，也不需要它——院内口径字典量级在千级，
 * 不需要为 35 万元素省 14MB 的优化。故容器换成 JDK 集合，
 * <b>算法语义一字未改</b>：
 *
 * <ul>
 *   <li>{@code indexMap} 用 {@code -1} 作「已登记未访问」哨兵，
 *       并保留 {@code !containsKey → continue} 的外节点跳过；</li>
 *   <li>{@code lowLink} 回填时机（递归返回后与在栈分支分别取 min）；</li>
 *   <li><b>分批处理语义</b>：分量先进 {@code current} 集合，
 *       只有 {@code currentSize() >= batchSize} 才 flush 成一条输出；
 *       跑完一遍后若 {@code current} 非空再补一次 flush。
 *       这条语义是本类的行为基线所在——它意味着<b>连续的孤立单点分量
 *       会被合并进同一条输出</b>，调用方不能把输出条数当分量个数用。</li>
 * </ul>
 *
 * <p>因此本项目有<b>两种</b>调用方式，缺一不可：
 * <ul>
 *   <li>{@code batchSize = 1}：每检出一个分量立即 flush，输出即精确的分量划分，
 *       环判定走这条；</li>
 *   <li>{@code batchSize = N}：保留源实现的分批合并语义，
 *       对照用例（8 节点、batchSize=3）走这条。</li>
 * </ul>
 *
 * <p>迭代顺序由调用方通过 {@code run(ids)} 的入参给定。参考实现的对照组
 * 隐含依赖 primitive open-hash-map 的槽位遍历顺序，本移植改为由调用方显式指定，
 * 以免 JDK 集合的哈希顺序变化悄悄改掉行为基线。
 */
public final class LongTarjan {

    private final int batchSize;
    private final LongFunction<List<Long>> getFollowers;

    private final List<Long> idStack = new ArrayList<>();
    private final Map<Long, Integer> indexMap = new HashMap<>();
    private final Map<Long, Integer> lowLinkMap = new HashMap<>();
    private final List<Set<Long>> components = new ArrayList<>();

    private int index;
    private Set<Long> current;

    /**
     * @param batchSize    分批阈值；{@code >= 1}。{@code 1} 表示每分量单独成条
     * @param getFollowers 给定节点的出边邻居
     */
    public LongTarjan(int batchSize, LongFunction<List<Long>> getFollowers) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("分批阈值必须 >= 1，实际为 " + batchSize);
        }
        if (getFollowers == null) {
            throw new IllegalArgumentException("出边提供函数不能为空");
        }
        this.batchSize = batchSize;
        this.getFollowers = getFollowers;
    }

    /**
     * @param ids 参与遍历的节点，<b>顺序即行为</b>（见类注释）
     * @return 分批 flush 后的分量列表
     */
    public List<Set<Long>> run(Collection<Long> ids) {
        if (ids == null) {
            throw new IllegalArgumentException("待遍历节点集合不能为空");
        }
        for (Long id : ids) {
            indexMap.put(id, -1);
        }
        for (Long id : ids) {
            if (indexMap.get(id) == -1) {
                visit(id);
            }
        }
        if (currentSize() > 0) {
            flushBatch();
        }
        return components;
    }

    private void visit(long currentId) {
        indexMap.put(currentId, index);
        lowLinkMap.put(currentId, index);
        index++;

        idStack.add(currentId);

        List<Long> followers = getFollowers.apply(currentId);
        if (followers != null) {
            for (Long follower : followers) {
                long currentFollowerId = follower;

                // 外节点不在本图内，直接跳过（参考实现的 containsKey 分支）
                if (!indexMap.containsKey(currentFollowerId)) {
                    continue;
                }

                if (indexMap.get(currentFollowerId) == -1) {
                    visit(currentFollowerId);
                    lowLinkMap.put(currentId, Math.min(lowLinkMap.get(currentId), lowLinkMap.get(currentFollowerId)));
                } else if (idStack.contains(currentFollowerId)) {
                    lowLinkMap.put(currentId, Math.min(lowLinkMap.get(currentId), indexMap.get(currentFollowerId)));
                }
            }
        }

        if (lowLinkMap.get(currentId).intValue() == indexMap.get(currentId).intValue()) {
            long sccMember = removeLast();

            if (currentId == sccMember) {
                addToCurrent(sccMember);
                if (currentSize() >= batchSize) {
                    flushBatch();
                }
            } else {
                addToCurrent(sccMember);
                do {
                    sccMember = removeLast();
                    addToCurrent(sccMember);
                } while (currentId != sccMember);

                if (currentSize() >= batchSize) {
                    flushBatch();
                }
            }
        }
    }

    private int currentSize() {
        if (current == null) {
            return 0;
        }
        return current.size();
    }

    private void addToCurrent(long sccMember) {
        if (current == null) {
            current = new LinkedHashSet<>();
        }
        current.add(sccMember);
    }

    private long removeLast() {
        return idStack.remove(idStack.size() - 1);
    }

    private void flushBatch() {
        components.add(current);
        current = null;
    }

    /** 便捷入口：取精确分量划分（每分量单独成条），供环判定使用。 */
    public static List<Set<Long>> componentsOf(Collection<Long> ids, LongFunction<List<Long>> followers) {
        return new LongTarjan(1, followers).run(ids);
    }
}