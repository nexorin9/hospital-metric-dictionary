# 规模基准报告

本报告由 `ScaleBenchmark` 在**内存 H2 的脱敏数据集**上跑出，数据仅属测试数据层，不是最终对接面，也不接触院内库；院内凭据一律从环境变量注入。

## 一、本轮数据集

| 项 | 值 |
|---|---|
| 口径条目总数 | 10000 条 |
| 不同口径编码 | 8750 个 |
| 层级链 | 219 条 |
| 登记声明依赖边 | 16841 条 |
| 派生规则依赖边 | 461 条 |
| 依赖边合计 | 17302 条 |
| 数据集内容指纹 | `50d1c74826fdbaeeec2c` |

同一规模、同一种子必得同一份数据集，指纹相同即证明可复现；换种子指纹即变。

## 二、时延基准（P50 / P95）

| 场景 | 本轮工作量 | 样本数 | 最快 | P50 | P95 | 最慢 | 验收阈值(P95) | 结论 |
|---|---|---|---|---|---|---|---|---|
| 候选口径集查询 | 取全库非废止口径 7437 条 | 30 | 5.408 ms | 6.232 ms | 20.356 ms | 23.921 ms | 250 ms | 达标（余量 229.644 ms） |
| 表达式展开 | 表达式「window: 2022-01-01/2024-12-31」逐条判定 7437 条候选 | 12 | 9.998 ms | 12.496 ms | 16.743 ms | 16.743 ms | 900 ms | 达标（余量 883.257 ms） |
| 变更影响分析 | 对 10 条抽样口径各做一次（节点 8750、边 17302） | 10 | 17.368 ms | 19.350 ms | 31.716 ms | 31.716 ms | 600 ms | 达标（余量 568.284 ms） |

只取 P50 与 P95 作为验收依据：平均值会被偶发的 GC 与首轮 JIT 编译带偏，P50 说明常态、P95 说明用户最坏要等多久。

阈值取「本机实测基线的 2 倍」——既留出不同机器、不同 JDK 的余量，又能在出现数量级的回退时立刻报出来。

### 场景说明

- **候选口径集查询**（`candidate_query`）：展开前取全库非废止口径（expansionCandidates），含 status 过滤与按编码排序
- **表达式展开**（`expand`）：解析统计表达式并逐条判定候选口径，产出候选集与拒绝原因
- **变更影响分析**（`impact`）：对一条口径重建依赖图并检出直接与二层下游，产出影响清单

## 三、索引命中验证

| 索引 | 是否命中 | 服务的查询 | 执行计划 |
|---|---|---|---|
| `idx_caliber_status_updated` | 命中 | `SELECT caliber_code, version, updated_at FROM caliber WHERE status = ? ORDER BY updated_at ASC LIMIT 20` | `SELECT "CALIBER_CODE", "VERSION", "UPDATED_AT" FROM "PUBLIC"."CALIBER" /* PUBLIC.IDX_CALIBER_STATUS_UPDATED: STATUS = ?1 */ WHERE "STATUS" = ?1 ORDER BY 3 FETCH FIRST 20 ROWS ONLY` |
| `pk_caliber` | 命中 | `SELECT caliber_code, version, status FROM caliber WHERE caliber_code = ? ORDER BY version ASC` | `SELECT "CALIBER_CODE", "VERSION", "STATUS" FROM "PUBLIC"."CALIBER" /* PUBLIC.PRIMARY_KEY_4: CALIBER_CODE = ?1 */ WHERE "CALIBER_CODE" = ?1 ORDER BY 2` |
| `pk_caliber` | 命中 | `SELECT caliber_code, version, status, parent_code FROM caliber WHERE status <> ? ORDER BY caliber_code ASC, version ASC` | `SELECT "CALIBER_CODE", "VERSION", "STATUS", "PARENT_CODE" FROM "PUBLIC"."CALIBER" /* PUBLIC.PRIMARY_KEY_4 */ WHERE "STATUS" <> ?1 ORDER BY 1, 2 /* index sorted */` |

各条热路径均已走上预期索引：`(status, updated_at)` 服务待确认与废止队列；`(caliber_code, version)` 由主键自身承担版本链回溯与展开主路径的候选集排序——此前另建的同列序索引在实测执行计划里从未被选中，本轮已随 DDL 撤掉，省下一份存储与一次写放大。

## 四、可执行调优提示

### 候选口径集查询

- **分页**：候选口径集一次返回 7437 条，展开要逐条判定，耗时随候选数线性涨
  - 做法：在展开入口把候选集改成按键分页取用（默认每页 500 条），或先按业务域过滤再展开，避免整库进内存
- **限定层级范围**：本轮数据集已达 10000 条，按层级分成 219 条链，带上层级条件会退化成逐条上溯
  - 做法：统计员按业务域限定到 1~3 层再展开；层级条件的命中应在候选集过滤阶段完成，不要留到逐条判定时再去查祖先

### 表达式展开

- **分页**：候选口径集一次返回 7437 条，展开要逐条判定，耗时随候选数线性涨
  - 做法：在展开入口把候选集改成按键分页取用（默认每页 500 条），或先按业务域过滤再展开，避免整库进内存
- **限定层级范围**：本轮数据集已达 10000 条，按层级分成 219 条链，带上层级条件会退化成逐条上溯
  - 做法：统计员按业务域限定到 1~3 层再展开；层级条件的命中应在候选集过滤阶段完成，不要留到逐条判定时再去查祖先

### 变更影响分析

- **分页**：候选口径集一次返回 7437 条，展开要逐条判定，耗时随候选数线性涨
  - 做法：在展开入口把候选集改成按键分页取用（默认每页 500 条），或先按业务域过滤再展开，避免整库进内存
- **限定层级范围**：本轮数据集已达 10000 条，按层级分成 219 条链，带上层级条件会退化成逐条上溯
  - 做法：统计员按业务域限定到 1~3 层再展开；层级条件的命中应在候选集过滤阶段完成，不要留到逐条判定时再去查祖先

## 五、复现方式

```bash
# 跑一次 1 万条规模的基准并覆盖本报告
java -cp target/classes com.hospital.metricdict.bench.ScaleBenchmarkMain docs/benchmark.md
```

阈值可在 `Scenario` 中调整；数据集规模与种子在 `ScaleBenchmark.open(size, seed)`。报告里所有数字都来自同一次运行，重跑后可逐格对照。
