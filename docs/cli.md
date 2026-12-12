# 接口与运维速查

README 只留最常用的路径；本文是完整清单：全部页面与端点、表单/请求体字段、错误码、以及运维排障时的落点。
日常业务操作仍走浏览器页面（`http://localhost:8080`），本文供信息科排障、值守跑批与二次开发使用。

服务端口由 `SERVER_PORT` 决定，默认 `8080`。下文一律写作 `{base}` = `http://localhost:{SERVER_PORT}`。

---

## 一、页面端点（人操作的界面）

| 方法 | 路径 | 参数 | 页面内容 | 空参行为 |
|------|------|------|----------|----------|
| GET | `{base}/` | 无 | 诉求展开页：贴一句中文诉求 → 候选口径集 | 正常渲染 |
| POST | `{base}/expand` | 表单 `request`（必填） | 提交诉求后回到展开结果页 | 缺参 → `formError` |
| GET | `{base}/main` | `view`（可选，默认 `v_stat_outpatient`） | 主屏：上「诉求 → 候选口径集」，下「本批列挂载结果」 | 缺 `view` 走默认视图 |
| GET | `{base}/main/expand` | `view`、`request`（均可选） | 主屏 + 已展开的候选集 | `request` 为空白 → 表单错误「请先写一句口径诉求句…」，不静默出候选 |
| GET | `{base}/confirm` | `view`（可选） | 待确认清单 + 已发布清单 + 逐条确认/退回表单 | 无批次时明说「本批未产出」 |
| GET | `{base}/impact` | `caliber`（可选） | 变更影响清单：登记声明 / 规则派生 / 来源不明 三栏 + 二级下钻 | 缺 `caliber` 显示口径选择入口 |
| GET | `{base}/ledger` | `view`（可选） | 口径对照表 + 挂不上的列附片 | 未产出批次 → 「本批未产出」，不给空表 |
| GET | `{base}/unmapped` | `view`（可选） | 挂不上的列清单（逐列原因码与已尝试路径） | 同上 |
| GET | `{base}/runtime` | `view`（可选） | 运行摘要页：耗时、成功率、降级次数、模型调用统计 | 跨视图汇总 |

---

## 二、表单端点（人工确认与发布动作）

这几个端点由页面的表单提交触发，**只在人工点击时才会推进状态**。

### POST `{base}/confirm/confirm`

| 字段 | 必填 | 含义 |
|------|------|------|
| `colOrdinal` | 是 | 报表视图内的列序号 |
| `colName` | 是 | 列名（参与幂等键） |
| `caliberCode` | 是 | 目标口径编码 |
| `caliberVersion` | 是 | 目标口径版本号 |
| `sampleFingerprint` | 否 | 样例值指纹；给出则参与一致性校验，不符即拒收 |
| `confirmedBy` | 否 | 确认人；缺省取运行配置里的演示账号 |
| `rowVersion` | 否 | 乐观锁行版本；冲突返回 `CONFLICT` |
| `fieldName` / `semanticType` / `description` | 否 | 随写回一并下发的字段语义信息 |
| `view` | 否 | 视图名，缺省按运行配置默认视图 |

副作用顺序：**状态机校验 → 幂等键查重 → 乐观锁 CAS → 出站写回对接面 C → 写回成功才置「已发布」并推送 SSE `mapping-confirmed`**。任一环节失败都不写本地发布态。

### POST `{base}/confirm/reject`

| 字段 | 必填 | 含义 |
|------|------|------|
| `colOrdinal` / `colName` / `caliberCode` / `caliberVersion` | 是 | 定位被退回的那一条 |
| `operator` | 否 | 退回人 |
| `reason` | **业务上必填** | 退回原因，进审计且必填校验 |

### POST `{base}/impact/publish`

| 字段 | 必填 | 含义 |
|------|------|------|
| `caliber` / `version` | 是 | 要发布的口径与版本 |
| `operator` | 否 | 发布人 |
| `viewName` / `columnName` / `columnOrdinal` / `sourceSystem` / `sampleFingerprint` / `fieldName` / `semanticType` / `fieldNote` | 否 | 同时登记绑定列与字段语义的下发内容 |

即使绕过页面按钮直接调这个端点，服务端仍会跑一遍发布前校验与 `Tarjan` 成环判定，失败返回 `CYCLE_BLOCKS_PUBLISH` 并列出环内口径编码。

### POST `{base}/impact/exempt` / POST `{base}/impact/rollback`

| 端点 | 字段 | 说明 |
|------|------|------|
| `/impact/exempt` | `caliber`、`version`（必填）、`operator`、`reason` | 对成环依赖做**带理由的显式豁免**，豁免本身入审计可回放 |
| `/impact/rollback` | `caliber`、`archivedVersion`（必填）、`operator`、`reason` | 把某条口径回滚到已归档版本，走同一条状态机并留审计 |

---

## 三、JSON 端点（对接与值守脚本）

| 方法 | 路径 | 参数 / 请求体 | 返回 |
|------|------|---------------|------|
| POST | `{base}/api/expand` | JSON `{"request": "…"}` | `ExpandResult`：结构化表达式、规则指纹、`candidate_count`、`candidates[]`、`rejected{}` |
| POST | `{base}/api/expand/expression` | JSON `{"request": "…"}` | 同上，只做诉求 → 结构化表达式的解析一段 |
| GET | `{base}/api/caliber/{code}/versions/{version}` | 路径参数 | 单条口径版本的原文、生效期间、状态、依赖边 |
| GET | `{base}/api/health` | 无 | 存活与各对接面能力是否配置 |
| GET | `{base}/runtime/summary` | `view`（可选） | 运行摘要 JSON（耗时、成功率、降级次数、模型调用统计） |
| GET | `{base}/ledger/export.csv` | `view`（必填） | 口径对照表 CSV，UTF-8 BOM，`Content-Disposition: attachment`，同批次重复导出**逐字节一致** |
| GET | `{base}/unmapped/export.csv` | `view`（必填） | 挂不上的列清单 CSV |

## 四、SSE 通道

| 方法 | 路径 | 参数 | 说明 |
|------|------|------|------|
| GET | `{base}/api/events/stream` | `clientId`（可选）、请求头 `Last-Event-ID`（可选） | `text/event-stream`；首帧 `:connected`，随后推领域事件（`mapping-confirmed` 等）；断线可用 `Last-Event-ID` 续接 |
| GET | `{base}/api/events/status` | 无 | 当前订阅者数量与最近事件序号 |

```bash
curl -N http://localhost:8080/api/events/stream
```

---

## 五、错误码与降级对照

| 场景 | 错误码 | 系统行为 |
|------|--------|----------|
| 对接面 A 未配置 | `DB_NOT_CONFIGURED` | 显式报错，不回落本地假报表 |
| 对接面 B 未配置 | `TERMS_NOT_CONFIGURED` | 相关列标「未判定」，**不当成没有映射** |
| 对接面 B 操作未声明 | `TERMINOLOGY_OP_UNSUPPORTED` | 列出服务器实际声明的操作，拒绝猜测降级 |
| 对接面 C 未配置 | `DICT_NOT_CONFIGURED` | 发布被拒，提示需接入院内主数据服务 |
| 写回 4xx / 5xx | `DICT_CLIENT_ERROR` / `DICT_SERVER_ERROR` | 本地保持「待确认」，进重放队列，界面给错误码与重试入口；重试保留原确认人与确认时间 |
| 模型超时 / 不可达 / 结构不合法 | `MODEL_TIMEOUT` / `MODEL_CONNECTION_FAILED` / `MODEL_SCHEMA_INVALID` | 草稿标 `needs-review`，落回确定性路径，不写回、不推进状态 |
| 规则缺失或损坏 | `MISSING_ENGINE` / `RULE_FILE_MISSING` / `RULE_SYNTAX_ERROR` | 显式失败并**阻断发布**，不把缺失校验当通过 |
| 口径依赖成环 | `CYCLE_BLOCKS_PUBLISH` | 顶部告警 + 禁用发布，只能人工消解或带理由豁免 |
| 列名/序号/样例指纹对不上 | `COLUMN_ORDINAL_CONFLICT` / `FINGERPRINT_MISMATCH` | 拒绝确认，要求重新出样 |
| 状态非法跳转 | `ILLEGAL_TRANSITION` | 拒绝并回显当前态与目标态 |
| 并发确认冲突 | `CONFLICT` | 乐观锁 CAS，先到者结果不被覆盖 |
| 缺必填字段 | `MISSING_FIELD` | 400，指名缺哪个字段 |
| 该视图本轮无批次 | `COLUMN_NOT_FOUND` | 明确「本轮未产出」，不返回空表 |

---

## 六、值守与排障

```bash
# 1) 存活与对接面配置情况
curl -s http://localhost:8080/api/health

# 2) 某条口径挂载结果与运行摘要
curl -s "http://localhost:8080/runtime/summary?view=v_stat_outpatient"

# 3) 导出件逐字节稳定性自查（同一批次两次导出应完全一致）
curl -s "http://localhost:8080/ledger/export.csv?view=v_stat_outpatient" -o /tmp/a.csv
curl -s "http://localhost:8080/ledger/export.csv?view=v_stat_outpatient" -o /tmp/b.csv
cmp /tmp/a.csv /tmp/b.csv && echo IDENTICAL

# 4) 端到端闭环（展开 → 扫描 → 确认 → 导出 → 影响清单 → SSE）
bash scripts/demo_closed_loop.sh

# 5) 重新采集实测截图
bash scripts/capture_screenshots.sh
```

排障时的判断顺序：

1. **页面白屏或 500** → 先看 `/api/health`，确认是服务未起还是某个对接面不可达；
2. **列全是「未判定」** → 多半是对接面 B 未配置或超时（`TERMS_NOT_CONFIGURED`），不是「确实没有映射」；
3. **确认后仍是「待确认」** → 查对接面 C 是否配置、写回是否 4xx/5xx，重试入口在待确认页；
4. **发布按钮点不动** → 看影响清单页顶部告警，是否成环（`CYCLE_BLOCKS_PUBLISH`）；
5. **结果与上次不一样** → 对照表导出是逐字节幂等的，若不同说明批次已变或样例指纹变了，属预期。

> 本地协议替身（`tools/writeback_sink.py`、`tools/text_file_server.py`）与脱敏夹具**只用于本机演示与截图**，不是最终对接方式；院内接入一律按 README「对接现有系统」表中的三条对接面与凭据位配置。