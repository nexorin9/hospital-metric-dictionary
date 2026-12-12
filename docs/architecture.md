# 架构与实现说明

README 的「项目结构」只列到包一级；本文展开讲清楚**每个包负责什么、谁调谁、状态怎么流转、失败时停在哪一步**。

技术栈：Java 17 + Spring Boot 3.2.5 + Thymeleaf（服务端渲染，主屏与清单页都是页面）+ JDBC 直连（对接面 A）+ HTTP 客户端（对接面 B/C）。
持久化用内存表 + 样例文件，**没有**默认连任何真实生产库；院内接入按 README 配置表注入。

---

## 一、分层与包职责

### ① `caliber/` —— 口径本体与版本链（13 个类）

| 类 | 职责 |
|----|------|
| `Caliber` / `CaliberStatus` | 口径记录与状态枚举（`PROPOSED` / `PENDING_CONFIRM` / `PUBLISHED` / `RETIRED`） |
| `CaliberStateMachine` | **唯一**允许状态跳转的地方；非法跳转抛 `ILLEGAL_TRANSITION` 并回显当前态与目标态 |
| `TransitionInitiator` | 限定谁能发起哪类跳转（自动流转 vs 必须人工确认），防止越权推进 |
| `CaliberValidator` | 发布前校验（口径原文不得含「待定」等），失败阻断发布 |
| `CaliberWorkflowService` | 提案 → 发布 → 废止 → 回滚 的编排入口 |
| `BasisDigest` | 口径依据摘要（规则指纹 / 提示摘要 / 人工说明三类），用于判定「改了哪些下游」 |
| `CaliberRepository` / `CaliberAuditRepository` | 口径与审计的存取；审计只追加不修改 |
| `CaliberAuditEntry` | 一次状态变更的完整痕迹：谁、何时、从哪到哪、依据 |
| `DriverManagerDataSource` | 按环境变量装配对接面 A 的只读数据源 |
| `SampleCaliberLoader` / `CaliberSampleGenerator` | 脱敏夹具加载与生成，只服务于本机演示 |

### ② `expand/` —— 一句中文诉求 → 结构化口径表达式（9 个类）

`ExpandParser` → `RequestExpressionMapper` → `FacetMapper` → `CaliberSelector`，产出 `CaliberFacets` 与 `OptionNode/OptionValue`。
规则来自 `rule/`，命中与否带 `RuleFingerprint` 与缓存标记；被排除的候选由 `CaliberSelector` 连同**排除理由**一起返回，不静默丢弃。
`ExpandRunMain` 是离线跑批入口（便于值守挂定时任务）。

### ③ `messy/` —— 导出文件表头解析（14 个类）

真实导出的 CSV 的麻烦都在这一包：`EncodingDetector` / `EncodingDetector` 处理 GBK 与 UTF-8 混编，`BomMark` 判 BOM，`CsvRecordSplitter` 按物理行拆逻辑记录，`RowSkip` / `RowSkipReason` 记录被跳过的行**与原因**，`TruncationRecord` 记录超长截断，`DuplicateConflict` 标记重复列名冲突，`CsvLimits` 是防御性上限。
目标：**一份病案首页 CSV 直接丢进来也能读出列**，且读坏了要看得见。

### ④ `mapping/` —— 逐列挂载与人工确认（31 个类，本项目最大的一包）

匹配按**确定性优先**排序：`ColumnNameNormalizer` → `AliasTable`（精确/别名） → `LexicalOverlap`（模式） → `ConceptMapAlignmentService`（已发布映射、概念映射） → `CodingEquivalence`（编码等价）；全部落空才走 `model/` 的模型建议。
`DeterministicMatcher` 汇总各路径产出 `ColumnMatchResult`，每条结果**带 `AlignmentSource` 说明来自哪条路径**。
`IdempotencyKey` 由视图+列序号+列名+口径编码+版本算出，是确认动作的幂等键。
`MappingConfirmService` 是确认写回的主流程；`ColumnBindingRepository` 存挂载结果与 `rowVersion` 乐观锁字段；`DeidentificationGuard` 在写回与出站前拦去标识化样本。

### ⑤ `graph/` —— 口径依赖与成环判定（9 个类）

`DependencyGraphBuilder` 从三类来源建图：登记声明、规则派生（`DerivedDependencySource`）、历史引用。
`LongTarjan`（非递归版，避免深链爆栈）求强连通分量；`DependencyCycleGuard.assertPublishable` 是**发布闸门**——有环就返回 `CYCLE_BLOCKS_PUBLISH` 并列出环内编码。
`CycleExemption` / `CycleExemptionRepository` 存人工豁免：豁免必须带理由、进审计、可回放。

### ⑥ `impact/` —— 改口径前先看下游（5 个类）

`ChangeImpactService` 把「本次口径变更」拆成三栏：登记声明受影响、规则派生受影响、**来源不明**（声明与实际对不上的）。
`RuleNoteLookup` 回查规则依据行号；`ImpactListExporter` 导出可附会的影响清单。

### ⑦ `ledger/` —— 口径对照表（7 个类）

`LedgerAssembler` 把挂载结果拼成对照表，`LedgerBatch` / `LedgerBatchProvider` 固定一次批次（**导出内容与批次绑定，批次不变则导出逐字节一致**），`LedgerExporter` 写 UTF-8 BOM CSV，未挂载列作为同表附片附在后面。

### ⑧ `rule/` —— 规则引擎与发布闸门（16 个类）

`RuleSource` / `CompiledRule` / `RuleFingerprint` 是规则装载与指纹；`LineRuleEngine` 跑行式规则，`RuleScriptEngine` / `RuleScriptEngineRegistry` 支持按扩展名注册脚本引擎。
`RulePipeline` / `RulePipelineResult` 组织执行顺序；`RulePublishGate` + `RuleGuardedPublisher` 保证**规则缺失、语法错误、校验不过时一律阻断发布**，不把「没校验成」当「校验通过」。

### ⑨ `unmapped/` —— 挂不上的列怎么处置（11 个类）

`UnmappedEntry` 记录每列的 `MatchFailureCode`（`NO_CANDIDATE` / 服务不可达 / 指纹不符等）与 `AttemptedPath`（跑了哪几条路径）。
`NoFallbackGuard` 是关键防线：**术语服务不可达时不得回落成本地判定**，必须标「未判定」。`UnmappedDisposition` / `DispositionKind` 记录人工处置去向与理由，同样只追加审计。

### ⑩ `policy/` —— 阈值与分诊策略（13 个类）

`PathThresholdPolicy` / `ThresholdPolicyService` 决定各条匹配路径的置信度门槛，改动走 `ThresholdPolicyAuditRepository` 留痕。
`ConfidenceTriageService` 按 `ConfidenceBin` 把置信度分档，给出 `TriageDecision` 与 `TriageReason`，供页面直接呈现「哪些要人看、哪些可直接过」。

### ⑪ `prompt/` —— 提示模板管理（6 个类）

`PromptTemplate` + `PromptIdentity` + `PromptTemplateRegistry` / `PromptTemplateRepository`，改动产生 `PromptTemplateDiff`。
作用是**提示模板版本化**：模型建议用的哪一版模板可复现、可追责，不让提示词变成藏在代码里的隐式状态。

### ⑫ `model/` —— 唯一的模型出口（14 个类）

`ModelGateway` 是业务层唯一的模型调用口，**只实现 OpenAI-compatible 协议**；`OpenAiCompatibleModelGateway` 是它的实现，`ModelGatewayConfig` 从环境变量读 `baseUrl` / `apiKey` / `model` / `timeout`。
每次调用产出 `ModelCallTrace` / `ModelCallMeta` / `ModelCallAudit`（可审计），失败分 `ModelFailureKind`（超时、连不上、结构不合法），`ModelCallReplayService` 支持按同一 `PromptIdentity` + 模板版本重放。模型不可用时一律标 `needs-review` 落回确定性路径，**绝不代为推进状态**。

### ⑬ `integration/` —— 三条对接面（11 个类）

| 对接面 | 类 | 协议与方向 |
|--------|----|-----------|
| A 报表来源 | `ExportHeaderSource` | JDBC **只读**抽样表头；凭据 `HOSP_DB_*` |
| B 术语服务 | `TerminologyClient` + `FhirCapabilityGate` + `FhirTerminologyOperations` + `TerminologyCapability` | FHIR R4 `$expand` / `$translate`，**只读**；先过能力门，未声明的操作直接拒绝，不猜 |
| C 主数据写回 | `MasterDataPublishService` / `MasterDataWriteBackClient` / `PublishCommand` / `PublishCommandCodec` / `WriteBackResult` | HTTP **写**，凭据 `HOSP_DICT_*`；`WriteBackReplayQueue` + `WriteBackReplayQueueRepository` 负责失败重放 |

### 横切包

- `error/`：`DictionaryErrorCode`（统一错误码）、`ErrorTranslator`（异常 → 错误码）、`ErrorRedactor`（对外消息脱敏：去令牌、去连接串口令、去内部绝对路径）、`DictionaryExceptionAdvice` 的同源实现。
- `events/`：`MetricEvent` / `MetricEventType` / `MetricEventChannel`，SSE 推送的数据契约；`web/SseChannelController` 负责 `text/event-stream` 与 `Last-Event-ID` 续接。
- `web/`：15 个类，页面控制器 + 页面数据提供器（`MatchReportProvider` / `PendingMappingService` / `UnmappedListProvider` / `HeaderScanRun`），模板在 `resources/templates`。
- `config/`：`DictionaryConfiguration` 装配三条对接面与阈值策略，`ImpactConfiguration` 装配影响清单。
- `ops/`：运维侧指标口径（展开耗时、列映射命中率、待确认积压数、术语服务可达性）与进程内实现。
- `metrics/`：指标注册/读取口，业务侧只记账，导出到哪套采集体系由实现决定。
- `bench/`：批量压测（`ScaleBenchmark` / `Scenario` / `LatencyStats`）与调参建议（`TuningAdvisor`）。
- `eval/`：`PathComparisonEval` 在带标注的列集上跑各条匹配路径，`EvalReport` 给出每条路径的准确率/召回/误挂，`PathMetrics` 是对比口径。

---

## 二、口径状态机

```
PROPOSED ──提交确认──> PENDING_CONFIRM ──人工确认且写回成功──> PUBLISHED
    │                        │                                  │
    │                        └──人工退回（须填理由）──> PROPOSED │
    │                                                           │
    └──撤回──> PROPOSED <──发布回滚（指定归档版本）────────────┘
                                                              │
                                              废止 <──────────┘
```

- 状态只能经 `CaliberStateMachine` 变更，其他地方直接改状态视为缺陷；
- `PROPOSED → PUBLISHED` 不存在边：口径原文未被人看过、没进过对照表的版本，**不允许直接发布**；
- `PUBLISHED → RETIRED` 之后仍可回滚到已归档版本，回滚走同一条状态机并留审计；
- 发布前必经两道闸门：`CaliberValidator`（口径内容校验）+ `DependencyCycleGuard`（成环判定），任一不过即 `CYCLE_BLOCKS_PUBLISH` 或校验错误。

---

## 三、确认动作的执行顺序（不可颠倒）

```
HTTP 提交
  → ① 状态机校验（目标口径必须处于可确认态）
  → ② 样例指纹一致性校验（带了指纹才做；不符 = FINGERPRINT_MISMATCH）
  → ③ 幂等键查重（IdempotencyKey 已存在 → 幂等命中标记，不产生第二条）
  → ④ 乐观锁 CAS（row_version 不符 → CONFLICT，先到者的结果不被覆盖）
  → ⑤ DeidentificationGuard 去标识化检查
  → ⑥ 出站写回对接面 C（HTTP POST，真实字段规范，凭据从环境变量读）
  → ⑦ 写回成功 → 置 PUBLISHED → 追加审计 → 推送 SSE mapping-confirmed
     写回失败 → 保持 PENDING_CONFIRM + 落 WriteBackReplayQueue + 回错误码 + 给重试入口
```

**⑦ 之前任何一步失败都不会留下「已发布」状态**，重试保留原确认人与原确认时间，不静默改数据。

---

## 四、模块间的调用方向

```
web ──> expand ──> rule ──> caliber
 │        mapping ──────────────┘
 │        messy ──> mapping
 │        ledger / unmapped ──> mapping, caliber
 │        impact ──> graph, caliber, rule
 │        policy ──> mapping
 │        model ──> mapping（只提供建议，不改状态）
 │        integration ──> caliber（写回、展开）
 └──> events / metrics / ops / error
```

允许的依赖方向：`web → 业务包 → 基础包`；**不允许**业务包反向依赖 `web`，也不允许 `integration` 之外的包直接发 HTTP。

---

## 五、失败与降级一览

| 失败点 | 表现 | 系统行为 |
|--------|------|----------|
| 对接面 A 不可达 | 取不到列 | `DB_NOT_CONFIGURED`，显式报错，不回落假数据 |
| 对接面 B 不可达 | 候选名判不出 | 标「未判定」，**不回落成本地字典**（`NoFallbackGuard`） |
| 对接面 C 写回失败 | 确认提交了但没生效 | 保持待确认 + 重放队列 + 错误码 + 重试入口 |
| 模型超时/结构不合法 | 没有建议 | 标 `needs-review`，走确定性路径，状态不动 |
| 规则缺失/损坏 | 校验跑不起来 | `RULE_FILE_MISSING` / `RULE_SYNTAX_ERROR`，**阻断发布** |
| 依赖成环 | 影响算不出来 | `CYCLE_BLOCKS_PUBLISH`，禁用发布按钮，等人工消解或带理由豁免 |
| 表头脏数据 | 列读不出来 | 跳行并记录 `RowSkipReason`，清单里可见，不静默丢 |