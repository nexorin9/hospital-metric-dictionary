# 统计口径字典与字段对照系统

> 浏览器里贴一句取数诉求、拖一份厂商导出表头 → 屏幕列出「这句话对应的院内候选口径」和「每一列挂到了哪条口径 / 挂不上」→ 口径管理员逐条确认 → 写回院内主数据发布为正式口径版本 → 导出一张能对账的口径对照表。

统计口径归口岗最难的不是算数，是**对口径**：科室说「我要上个月某类器械的统方」，信息科翻口径 Excel 找对应口径；厂商导出的表头是 `DRUG_CD`、`AMT_TOT` 这类代码，没有字段说明谁也认不出；定完了还得手工整理材料找人入库。本系统把这三段接成一条可核对的闭环，**状态只能由人工确认推进**，模型不替人拍板。

## 适用场景 / 目标岗位

| 岗位 | 什么时候用 | 得到什么 |
|------|------------|----------|
| 信息科接口 / 数据工程师 | 科室丢来一句取数诉求 + 一份厂商导出表头 | 该诉求命中的院内候选口径集合（含口径原文与生效期间）、每列挂载草稿与置信度、挂不上的列清单 |
| 科室统计员 / 院办秘书 | 主任直对要一个数，手上只有厂商导出表 | 一张能对账的口径对照表，明确每列按哪条口径算、哪条口径现行有效 |
| 统计口径管理员（归口岗） | 收到待确认映射草稿 | 逐条确认 / 退回、发布正式口径版本、变更影响清单与环告警 |

## 能力要点

- **一句话落到院内口径**：把「上个月某类器械的统方」这句中文诉求解析成结构化口径表达式，展开出 ≥2 条院内候选口径并把口径原文直接摊开给科务会看。
- **每一列都给出出处，挂不上就说挂不上**：表头逐列挂到院内口径并显示置信度；匹配不上的列进独立的「挂不上的列」清单，**不做最近邻兜底**，不硬塞给最相近的口径。
- **术语服务不可达时显式报错**：对接面 B 不可用或未配置时屏幕直接报错误码并把该列标 `未判定`，**不静默当作「没有映射」**，避免信息科误以为「这列确实没有对应口径」。
- **状态只能由人工确认推进**：映射走 `提案 → 待确认 → 已发布 → 已废止` 状态机，模型输出一律先落 `待确认`；非法跳转被拒并给出当前态与目标态。
- **发布必须写回院内主数据才算数**：确认后走院内指标字典主数据接口发布口径版本；写回 4xx/5xx 时本地状态**不变**，该条进重放队列并在界面给出错误码与重试入口；改口径前先看变更影响清单，登记声明的下游与规则派生的下游分列展示，依赖成环时禁用发布按钮。

## 快速开始

### 依赖

- JDK 17+ 与 Maven 3.8+
- 浏览器（Chrome / Edge 近期版本，需支持 `EventSource`）
- 院内对接面按需：只读报表库账号、FHIR R4 术语服务端点、指标字典主数据服务端点；模型网关需 OpenAI-compatible 端点

### 安装

日常这条路走**浏览器**，不碰命令行：启动常驻服务后打开 `http://localhost:8080`，屏幕上直接出现主屏——上半屏是「诉求 → 候选口径集」（贴一句中文诉求，看到 ≥2 条候选及口径原文、生效期间），下半屏是「本批列挂载结果」（每列挂到哪条口径、置信度多少、哪几列挂不上）。挂载结果和确认动作通过页面实时刷新，业务人员全程不用回终端。

```bash
cd hospital-metric-dictionary
mvn -q -DskipTests package        # 打包出可运行的 fat-jar
```

### 配置

所有凭据位一律从环境变量读取，仓库内只保留 `.env.example` 占位（值不入库）。复制后按院内实际端点填写：

```bash
cp .env.example .env    # 再编辑 .env，填写 HOSP_DB_URL / TERMINOLOGY_BASE_URL / DICT_WRITE_BASE_URL / MODEL_* 等
```

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `HOSP_DB_URL` | （未配置） | 对接面 A：院内只读报表库 JDBC URL，驱动按 scheme 选择 |
| `HOSP_DB_USER` / `HOSP_DB_PASSWORD` | （未配置） | 对接面 A：只读账号与口令 |
| `TERMINOLOGY_BASE_URL` | （未配置） | 对接面 B：院内 FHIR R4 术语服务基址 |
| `TERMINOLOGY_TOKEN` | （未配置） | 对接面 B：Bearer 令牌 |
| `DICT_WRITE_BASE_URL` | （未配置） | 对接面 C：院内指标字典主数据服务基址（主路径） |
| `DICT_WRITE_TOKEN` | （未配置） | 对接面 C：写回令牌 |
| `MODEL_BASE_URL` | （未配置） | 模型网关基址（OpenAI-compatible） |
| `MODEL_API_KEY` | （未配置） | 模型网关密钥 |
| `MODEL_NAME` | （未配置） | 模型名；留空时由服务端自行挑选 |
| `MODEL_TIMEOUT` | `15` | 模型调用超时（秒），代码内默认 15 秒 |

未配置任一端点时，对应功能**显式报「未配置对接端点」**，不会静默回落到本地假接口。

### 构建与验证

```bash
mvn -q test                    # 全量测试
mvn -q test -Dtest=ExpandParserTest      # 单个模块的收窄测试
```

### 主命令速查

```bash
mvn spring-boot:run                       # 启动常驻服务，随后浏览器打开 http://localhost:8080
mvn -q -DskipTests package && java -jar target/hospital-metric-dictionary-0.1.0.jar   # 以 jar 方式启动
```

## 命令 / API / 配置说明

### 关键配置项

对接凭据位见上文「快速开始 → 配置」的表（11 项，全部只从环境变量读，代码与仓库里不出现真实值）。运行期行为开关如下：

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `SERVER_PORT` | `8080` | 服务端口；浏览器主屏与导出件都走这个端口 |
| `DICT_ZONE` | `Asia/Shanghai` | 「上个月」等相对期间按院内工作时间折算 |
| `DICT_SAMPLE_MODE` | `false` | 脱敏样例模式开关；置 `true` 时界面明确标注「样例库，非院内报表」 |
| `FHIR_TERMINOLOGY_TIMEOUT_MS` | `3000` | 对接面 B 单次调用超时；超时按不可达处理，该列标 `未判定` |
| `MODEL_TIMEOUT` | `15` | 模型调用超时（秒）；超时或结构校验失败即落回确定性路径 |

另有三条**不可配置、不可绕过**的行为约定：

- 模型只负责候选集内的语义排序与人话说明，**不决定哪条口径生效**；
- 写回成功才置 `已发布`，失败时本地状态不变；
- 发布前校验规则缺失或损坏时**显式失败并阻断发布**，不允许把「没校验」当成「校验通过」。

### CLI 子命令 / 接口端点

日常操作走浏览器页面；下表列给的是页面背后的路径，运维与排障时按 `docs/cli.md` 的字段清单调用。

| 命令或路径 | 用途 | 关键参数 |
|------------|------|----------|
| `GET /` | 展开页：贴一句诉求句 → 候选口径集 | 无 |
| `GET /main` | 主屏首屏（引导态 + 本批信息 + 术语服务状态） | `view` |
| `GET /main/expand` | 主屏：候选口径集 + 本批列挂载结果 + 挂不上的列 | `view`、`request`（诉求句） |
| `POST /api/expand` | JSON 展开候选口径集 | body：`{"request": "…"}` |
| `POST /api/expand/expression` | 直接给定结构化表达式展开 | body：`{"expression": "level: …, window: …"}` |
| `GET /api/caliber/{code}/versions/{version}` | 指定版本的口径原文与生效期间 | 路径变量 |
| `GET /api/health` | 存储与术语服务对接端点就绪状态 | 无 |
| `GET /api/events/stream` | SSE `text/event-stream` 推送通道 | 长连接 |
| `GET /confirm` | 待确认映射列表 | `view` |
| `POST /confirm/confirm` | 确认一条映射并触发三段写回 | 表单：`colOrdinal`、`colName`、`caliberCode`、`caliberVersion`、`confirmedBy`、`rowVersion` |
| `POST /confirm/reject` | 退回一条映射（原因必填） | 表单：`colOrdinal`、`colName`、`caliberCode`、`caliberVersion`、`operator`、`reason` |
| `GET /impact` | 变更影响清单（三类边分列、两级下游） | `caliber` |
| `POST /impact/exempt` | 对依赖环做**有签字的**显式豁免 | `caliber`、`version`、`operator`、`reason` |
| `POST /impact/rollback` | 按归档版内容生成新版本（不改写历史） | `caliber`、`archivedVersion`、`operator`、`reason` |
| `POST /impact/publish` | 发布：先过成环闸口，再走主数据三段写回 | `caliber`、`version`、`operator` 等 |
| `GET /ledger` / `GET /ledger/export.csv` | 口径对照表页面 / 导出（UTF-8 BOM） | `view` |
| `GET /unmapped` / `GET /unmapped/export.csv` | 挂不上的列清单页面 / 导出 | `view` |
| `GET /runtime` / `GET /runtime/summary` | 运行摘要页 / JSON 摘要 | 无 |

### 错误与降级

| 场景 | 表现 | 处理方式 |
|------|------|----------|
| 对接面 A 未配置 | `DB_NOT_CONFIGURED` | 显式报错，不回落本地假报表；先配 `HOSP_DB_URL` |
| 对接面 B 未配置 | `TERMS_NOT_CONFIGURED` | 显式报错，相关列标 `未判定`，不当成无映射 |
| 对接面 B 版本/操作不支持 | `TERMINOLOGY_OP_UNSUPPORTED` | 列出服务器实际声明的操作，拒绝猜测降级 |
| 对接面 C 未配置 | `DICT_NOT_CONFIGURED` | 发布动作被拒，提示需接入院内主数据服务 |
| 写回 4xx / 5xx | `DICT_CLIENT_ERROR` / `DICT_SERVER_ERROR` | 本地状态保持 `待确认`，进重放队列并显示错误码与重试入口；重试保留原确认人与确认时间 |
| 模型超时 / 不可达 / 结构校验失败 | `MODEL_TIMEOUT` / `MODEL_CONNECTION_FAILED` / `MODEL_SCHEMA_INVALID` | 草稿标 `needs-review`，落回确定性路径；不写回、不推进任何状态 |
| 规则引擎缺失或规则损坏 | `MISSING_ENGINE` / `RULE_FILE_MISSING` / `RULE_SYNTAX_ERROR` | 显式失败并**阻断发布**，不允许把缺失校验当成通过 |
| 口径依赖成环 | `CYCLE_BLOCKS_PUBLISH` | 页面顶部告警并禁用发布按钮，只能人工消解或带理由显式豁免 |
| 表头列名/序号与样例指纹对不上 | `COLUMN_ORDINAL_CONFLICT` / `FINGERPRINT_MISMATCH` | 拒绝确认并要求重新出样，不拿旧样例的新结论顶账 |
| 状态非法跳转 | `ILLEGAL_TRANSITION` | 拒绝并回显当前态与目标态 |
| 幂等键重复投递 / 并发确认冲突 | 幂等命中标记 / `CONFLICT` | 不产生第二条已发布记录；乐观锁 CAS，先到者的确认结果不被覆盖 |

### 对接现有系统

| # | 方向 | 对端系统 | 协议 | 读/写 | 凭据位 |
|---|---|---|---|---|---|
| A | JDBC | 院内只读报表库 / 视图 | JDBC（驱动按 URL scheme 选） | 只读 | `HOSP_DB_URL` / `HOSP_DB_USER` / `HOSP_DB_PASSWORD` |
| B | HTTP | 院内 FHIR R4 术语 / 码表服务 | HTTPS + FHIR R4：`POST {base}/ValueSet/$expand`、`POST {base}/ConceptMap/[id]/$translate` | 只读 | `TERMINOLOGY_BASE_URL` / `TERMINOLOGY_TOKEN` |
| C | HTTP | 院内指标 / 口径主数据服务 | HTTPS + JSON：`PUT /api/dict/metric-mapping/{id}`、`POST /api/dict/metric/{code}/versions`、`POST /api/dict/field-semantics` | **写** | `DICT_WRITE_BASE_URL` / `DICT_WRITE_TOKEN` |

- 接入 B 前先 `GET {base}/metadata` 读 CapabilityStatement 做能力闸门；版本或所需操作未声明即显式拒绝。跨系统匹配**只使用已发布的 ConceptMap**，草稿与待确认映射永不参与匹配。
- 测试中的本地协议替身与脱敏夹具只存在于测试数据层，**不是**最终对接方式。

## 典型场景

### 场景 1：科室一句诉求，信息科找口径

1. 科室在群里发「我要上个月某类高值耗材的统方」；信息科打开主屏把它贴进诉求框。
2. 系统列出 ≥2 条院内候选口径及口径原文、生效期间；逐条确认是现行版本而非已废止版本后，把候选集或对照表发给科室。

```bash
# 浏览器里直接打开就是主屏；下面是同一件事的命令行等价写法（query 需 percent-encode）
curl -s "http://localhost:8080/main/expand?view=v_stat_outpatient&request=<percent-encoded>"
curl -s -X POST http://localhost:8080/api/expand -H "Content-Type: application/json" \
  -d '{"request":"上个月某类高值耗材的统方"}'
```

### 场景 2：厂商表头逐列挂载并逐条确认

1. 拖入一份脱敏表头 CSV（≤20 列），系统给出每列的候选口径、置信度与匹配路径；挂不上的列单独成片列出（列名、列序、已尝试路径、失败原因），不被强行归类。
2. 口径管理员逐条「确认」或「退回」（退回必须填原因）；确认动作触发写回，写回成功后才显示已发布。

```bash
# 页面表单提交的就是这组字段；确认成功后 SSE 推一条 mapping-confirmed
curl -s -X POST http://localhost:8080/confirm/confirm -H "Content-Type: application/x-www-form-urlencoded" \
  --data-urlencode "colOrdinal=2" --data-urlencode "colName=门诊诊断人次统计口径" \
  --data-urlencode "caliberCode=MT-OUT-DIAG-001" --data-urlencode "caliberVersion=2" \
  --data-urlencode "confirmedBy=口径管理员A" --data-urlencode "rowVersion=1"
# 退回是同一路径的另一个表单：/confirm/reject，reason 为必填，原因会进审计
```

### 场景 3：改口径前查下游，成环则阻断

1. 口径管理员准备修订一条现行口径，先看变更影响清单：直接下游与二级下游分层，declared 与 derived 分列。
2. 若发现依赖成环，页面顶部告警并列出环内口径编码、禁用发布按钮；人工消解依赖或填写理由显式豁免后才能发布，豁免本身入审计可回放。

```bash
# 浏览器打开 http://localhost:8080/impact?caliber=MT-OUT-DIAG-001 即可看清单
curl -s "http://localhost:8080/impact?caliber=MT-OUT-DIAG-001" | grep -o '登记声明\|规则派生\|来源不明'
```

## 输出样例

下面四段全部是**本机实跑**的响应字节（脱敏样例表头，2026-10-11 采集），不是手写示意；为控制篇幅做了截取，逐字节全文见 `docs/examples.md`。

### 候选口径集

`POST /api/expand` 返回结构化表达式 + 候选口径 + **被规则挡下的口径及原因**（挡下原因与候选一并返回，便于科务会上解释「为什么它不在里面」）：

```json
{ "expression": "level: LV-INPATIENT", "parsed_form": "并列选项形式",
  "rule": { "file": "sample-data/calibers.rules.linecheck", "fingerprint": "fbe75c67…" },
  "candidate_count": 3,
  "candidates": [ { "caliber_code": "MT-IN-BED-001", "version": 1, "caliber_name": "住院在院人次统计口径",
    "caliber_text": "统计区间内任一时点处于在院状态的人次，含跨科室转科，按住院流水号去重。",
    "effective_from": "2024-01-01", "status": "PUBLISHED" } ],
  "rejected": { "MT-IN-DIS-002 v1": ["未通过发布前校验：caliber_text 不得包含 '待定'（第 11 行）"] } }
```

### 列挂载结果与挂不上的列

同一批 6 列表头：2 列挂上（置信度 0.95）、4 列挂不上。**挂不上的列单列成片，带已尝试路径与失败码**；`nearest_caliber_code` 一栏刻意留空——挂不上就是挂不上，系统**不填最近候选**充数：

```csv
view_name,col_ordinal,col_name,failure_code,failure_reason,attempted_paths,unmapped_reason,nearest_caliber_code
v_stat_outpatient,1,科室,NO_CANDIDATE,该路径未产出任何候选,精确 未跑；别名 未跑；模式 未跑；已发布映射 未跑；模型 未跑,NO_HIT,
```

### 口径对照表导出

`GET /ledger/export.csv`（UTF-8 BOM，Excel 直接双击可读）——前两行是中文注释行，随后是对照表本体，末尾附「同表附片」列挂不上的列：

```csv
口径编码,口径名称,口径原文摘要,生效期间,报表视图,列序号,列名,样例指纹,置信度,确认人,确认时间,当前状态
MT-OUT-DIAG-001,门诊诊断人次统计口径,在第 1 版基础上纳入互联网医院复诊人次，退号冲销改按挂号流水号逐条回冲。,2025-07-01 至 至今,v_stat_outpatient,2,门诊诊断人次统计口径,29f3d442…,0.95,信息科-演示账号,2026-10-11 20:25:11,已发布
```

### 变更影响清单

三类边**分栏展示**（登记声明 / 规则派生 / 来源不明），每栏内再分直接下游与二级下游：

```text
登记声明（登记表写明的下游）   规则派生（规则跑出来的下游，带规则指纹）   来源不明（查不到依据，不混入前两栏）
  住院统计月报                    （本样例口径派生栏为空）                 → 未登记口径 门诊统计月报 / 互联网医院运营报表
派生栏空不等于没有派生依赖：三类都要看。
```

## 概念 / 实测对照

### 视觉目标

见 `docs/concepts/visual-target.md`（结构化视觉目标卡，含起始态 / 首个可用瞬间 / 成形态三态、配色色值、字号层级、留白密度与「必须技术可达」的元素清单）。本轮环境不具备图像生成能力，因此**只保留结构化目标卡，不放任何伪造图片**。

### 实测证据

以下四张全部是**服务真实跑起来之后的渲染结果**：三张界面图直接打运行中的 8080 端口，一张导出件图是把 `/ledger/export.csv` 的真实响应字节交给 `tools/text_file_server.py` 以 `text/plain; charset=utf-8` 原样吐回后由浏览器显示（浏览器对 `.csv` 默认走下载不渲染，故用该小工具按字节显示）。没有后期绘制，也没有「事后效果图」。采集命令：`bash scripts/capture_screenshots.sh`。

![候选口径集主屏：6 列表头扫描挂上 2 列（0.95 精确）、挂不上 4 列，挂载阈值 0.55](docs/screenshots/main-candidate-set.png)

![确认后待确认列表：1 条待确认 + 1 条已发布（MT-OUT-DIAG-001 第 2 版，确认人 信息科-演示账号，行版本 1）](docs/screenshots/confirm-pending-after-confirm.png)

![变更影响清单：MT-OUT-DIAG-001 第 2 版已发布，改这条口径会影响谁（登记声明 0 条 / 规则派生 0 条 / 来源不明 2 条，明确标注不混进前两栏）](docs/screenshots/impact-change-list.png)

![导出口径对照表片段：口径原文摘要 + 生效期间 + 绑定列三元组与样例指纹 0.95 + 确认人/确认时间 + 状态，附「同表附片」列出 4 行挂不上的列 NO_CANDIDATE](docs/screenshots/ledger-export-fragment.png)

**采集时的真实状态**（看图前先知道这一屏背后发生了什么）：数据源是采集时拼的脱敏表头 `out/demo-header-v_stat_outpatient-batch-a.csv`（6 列，全部为口径样例文案、无真实字段），它属于运行期产物、已在发布前清理中删除，仓库只留可复现样例 `src/main/resources/sample-data/headers/outpatient-stat-header.csv`（12 列）；4 张图采集在**同一次闭环跑完之后**，所以主屏里 `MT-OUT-DIAG-001` 已显示「第 2 版 已发布」；写回对端是本地承接替身 `tools/writeback_sink.py`（端口 18097），**不是**院内生产主数据系统，凭据只从环境变量读、不入代码不进仓库；本机**没有 Maven**，服务由 DataGrip 自带 JBR 直接启动（启动参数与端口不变，产品代码路径与打包产物一致）。完整闭环的真实终端输出留在 round 根目录 `logs/task34-closed-loop.log`（挂上 2 列 / 挂不上 4 列 / 确认 POST 200 / 导出 1831 字节），三段写回的请求与响应留在 `logs/task34-writeback-sink.log`（3 次出站调用共用同一幂等键）。

> **诚实标注**：上面四张是**实测**，`docs/concepts/visual-target.md` 是**目标**。差距如实说清：①目标卡里设想的三态配色与字号层级没有全部落地，实测界面是朴素的信息密度优先（表格密、行高小、以可读性为准）；②目标卡的「成形态」设想一个更紧凑的双栏工作台，实测仍是无侧栏的单页表格流；③术语服务一栏实测显示「对端不可达 / 未配置对接端点」，正是视觉目标里设想但本轮未接通的部分，**没有**为了好看把它涂成已连通。本项目不声称两者完全一致，也不生成事后效果图去抹平差距。

## 架构与数据流

```
┌──────────────────────┐      ┌───────────────────────────────────────────┐
│ 输入                  │      │ 主路径（常驻服务）                          │
│  · 一句中文取数诉求    │─────▶│  诉求 → 结构化口径表达式（映射层）          │
│  · 厂商导出表头 CSV    │      │  表达式 → 候选口径集（展开服务）            │
│  · 院内口径字典制品    │─────▶│  列名+样例值 → 映射草稿（确定性 → 模型排序） │
└──────────────────────┘      │  草稿 → 待确认（状态机，唯一推进者=人工）    │
                              └───────────────┬───────────────────────────┘
                                              │ 人工确认后才允许写回
       ┌──────────────────────────────────────┴───────────────────────────┐
       │ 对接面 A（JDBC 只读）   对接面 B（FHIR R4 只读）   对接面 C（写回） │
       │ 报表库/视图表头与样例    $expand / $translate        主数据口径版本 │
       └──────────────────────────────────────────────────────────────────┘
                    ┌─────────────────────────┴────────────────────────┐
                    │ 产物：口径对照表 · 变更影响清单 · 重放队列 · 审计  │
                    └──────────────────────────────────────────────────┘
```

### 关键不变量

- **状态不被模型推进**：任何非人工确认路径调用状态迁移都被拒；模型输出只能落 `待确认`。
- **写回成功才置已发布**：写回 4xx/5xx 时本地发布态不变，进重放队列且不生成新的确认审计。
- **幂等键**：`(view_name, col_name, sample_fingerprint, 口径版本)`；同键重复投递不产生第二条已发布记录；并发确认走乐观锁 CAS，冲突方显式返回 `CONFLICT`。
- **样例值一致性校验位**：`sample_fingerprint` 与入库样例不符时拒绝挂载并提示「样例形态已变，需重新确认」；样例值每列 ≤20 且必须去标识化，疑似身份证 / 手机号形态直接拒收。
- **失败不静默改数据**：规则引擎缺失、术语服务不可达、依赖成环均显式失败并阻断发布，不把「缺失校验」当成「校验通过」。

## 安全与合规边界

- 本系统**不产出诊断或治疗建议**，只做统计口径归口与字段对照；口径原文照录院内字典制品，不改写不推断。
- 状态推进的唯一责任人是统计口径管理员的人工确认动作；模型输出永远是草稿，且草稿默认 `待确认`。
- 接入的厂商表头样例值每列 ≤20 且必须去标识化，命中疑似患者可识别明细形态（18 位身份证 / 11 位手机号）直接拒收并报错。
- 审计只记录「谁把哪条口径改成什么、何时、依据什么」；模型调用只存摘要指纹不存明文，对外错误消息不含令牌、连接串口令与内部绝对路径。凭据一律只从环境变量读，仓库内只留 `.env.example` 占位。

## 验收与自检

| 验收项 | 命令 | 期望结果 |
|--------|------|----------|
| 服务可启动且主屏可渲染 | `mvn spring-boot:run` 后 `curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/main` | 返回 `200`，HTML 含主屏骨架 |
| 诉求句 → 候选口径集 | `curl -s -X POST http://localhost:8080/api/expand -H "Content-Type: application/json" -d '{"request":"门诊诊断人次按挂号流水逐条算"}'` | `candidate_count ≥ 2`，各候选含口径原文与生效期间 |
| 表头逐列挂载不兜底 | `curl -s "http://localhost:8080/main/expand?view=v_stat_outpatient&request=门诊诊断人次"` | 已挂载列进对照表；`NO_CANDIDATE` 列进附片并带已尝试路径，无最近邻兜底 |
| 导出逐字节稳定 | 连续两次 `curl -s "http://localhost:8080/ledger/export.csv?view=v_stat_outpatient"` 后 `cmp` | 两次输出完全一致，响应头含 UTF-8 BOM 与 `attachment` 文件名 |
| 写回成功才置已发布 | 浏览器在「待确认」页确认一条映射 | 写回成功后为 `已发布`；未接入主数据时保持 `待确认`，SSE 收到 `mapping-confirmed` |
| 成环阻断发布 | 在「变更影响」页对成环口径点发布 | 返回 `CYCLE_BLOCKS_PUBLISH` 并列出环内口径编码，发布按钮禁用 |
| 未配置术语服务显式报错 | 不设 `TERMINOLOGY_BASE_URL` 后请求展开 | 响应含 `TERMS_NOT_CONFIGURED`，不返回本地假码表兜底结果 |
| 全量测试通过 | `mvn -q test` | 0 failures / 0 errors |

## 项目结构

```
hospital-metric-dictionary/
├── pom.xml                     # Maven 构建：Spring Boot Web + JDBC + H2（测试数据层）+ JUnit 5
├── LICENSE                     # MIT 许可证正文
├── .env.example                # 全部对接与模型凭据位占位（值不入库）
├── .gitignore                  # 排除 .env / target / logs / out / 缓存等
├── qrcode.jpg                  # README 关注区块配图
├── docs/
│   ├── cli.md                  # 全部端点、请求体字段、错误码与运维排障
│   ├── examples.md             # 输出样例逐字节全文（候选集 / 挂不上清单 / 对照表 / SSE）
│   ├── architecture.md         # 口径状态机、依赖成环判定、写回与重放时序
│   ├── benchmark.md            # 规模压测与调参建议（列数 / 口径数 / 阈值）
│   ├── concepts/visual-target.md   # 结构化视觉目标卡（起始态 / 首个可用瞬间 / 成形态）
│   └── screenshots/            # 真实运行截图（服务跑起来后采集，非设计稿）
├── scripts/                    # demo_closed_loop.sh 端到端演示（展开→扫描→确认→导出→影响清单→SSE）；capture_screenshots.sh 采集实测截图
├── tools/                      # 本机演示用小工具（不参与产品主路径）
│   ├── writeback_sink.py       #   写回承接端：只用于本机演示，非院内主数据系统
│   └── text_file_server.py     #   按字节回显导出件，便于截图
└── src/
    ├── main/
    │   ├── java/com/hospital/metricdict/
    │   │   ├── MetricDictionaryApplication.java  # 常驻服务入口
    │   │   ├── caliber/  expand/  messy/  mapping/  graph/  impact/   # 模块①–⑥：口径与版本链、诉求展开、脏表头、逐列挂载、成环检测、影响清单
    │   │   ├── ledger/  rule/  unmapped/  policy/  prompt/  model/    # 模块⑦–⑫：对照表导出、发布前校验、未挂载处置、阈值策略、提示模板、模型网关
    │   │   ├── integration/  terms/  error/  events/                 # 模块⑬ 与横切：A/B/C 三条对接面、统一错误码与脱敏、事件通道
    │   │   ├── metrics/  ops/  bench/  eval/  config/  web/          # 运行指标、运行摘要、压测调参、路径对照评测、配置装配、页面与 SSE 控制器
    │   │   └──（逐包职责与调用关系见 docs/architecture.md）
    │   └── resources/
    │       ├── application.properties   # 服务端口、路径与开关默认值
    │       ├── schema.sql               # 口径 / 版本 / 确认 / 审计 / 豁免 表结构
    │       ├── templates/               # 主屏、确认页、影响清单、对照表、错误页等模板
    │       └── sample-data/             # 脱敏样例口径、规则文件与厂商表头（仅测试数据层）
    └── test/java/com/hospital/metricdict/   # 与上表模块一一对应用例（解析对照、状态机、SCC、三条对接面等）
```

## License

MIT（许可证正文见同目录 `LICENSE`）

---

## 关注我们

欢迎扫码关注公众号，获取项目更新与交流加群：

![关注我们](qrcode.jpg)