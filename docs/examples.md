# 输出样例（脱敏）

本文贴的是本机闭环跑批真实产出的文件内容，逐字节取自运行期产物目录 `out/`（由 `scripts/demo_closed_loop.sh` 生成，
`.gitignore` 已排除，不随仓库入库；下面的正文即为当时的真实字节）；演示账号与时间戳可忽略。
口径编码、列名、样例均为脱敏夹具，**不含任何真实患者、费用或病案数据**。

---

## 一、诉求展开结果 `out/candidates.json`

对应命令：

```bash
curl -s -X POST http://localhost:8080/api/expand \
  -H "Content-Type: application/json" \
  -d '{"request":"住院口径"}'
```

真实输出（节选，字段原样）：

```json
{
  "expression" : "level: LV-INPATIENT",
  "parsed_form" : "并列选项形式",
  "facets" : { "level" : "LV-INPATIENT", "window_from" : null, "window_to" : null, "exclusions" : [ ] },
  "rule" : {
    "file" : "sample-data/calibers.rules.linecheck",
    "extension" : "linecheck",
    "registered_engines" : [ "linecheck" ],
    "fingerprint" : "fbe75c671f33ef43f324d66ba60484b85151f344",
    "cache_hit" : false
  },
  "blocked" : false,
  "candidate_count" : 3,
  "candidates" : [ {
    "caliber_code" : "LV-INPATIENT", "version" : 1, "caliber_name" : "住院口径层级",
    "parent_code" : null,
    "caliber_text" : "住院条线口径的上位层级，展开住院类口径时作为层级锚点使用。",
    "effective_from" : "2024-01-01", "effective_to" : null, "status" : "PUBLISHED",
    "declared_downstream" : [ "住院统计月报", "DRG 分组结果核对" ]
  }, {
    "caliber_code" : "MT-IN-BED-001", "version" : 1, "caliber_name" : "住院在院人次统计口径",
    "parent_code" : "LV-INPATIENT",
    "caliber_text" : "统计区间内任一时点处于在院状态的人次，含跨科室转科，按住院流水号去重。",
    "status" : "PUBLISHED",
    "declared_downstream" : [ "住院统计月报", "床位使用率核算" ]
  }, {
    "caliber_code" : "MT-IN-COST-001", "version" : 1, "caliber_name" : "住院次均费用统计口径",
    "parent_code" : "LV-INPATIENT",
    "caliber_text" : "住院总费用除以出院人次；总费用含自费与医保支付两部分，不含押金流水。",
    "status" : "PROPOSED", "declared_downstream" : [ "住院费用分析表" ]
  } ],
  "rejected" : {
    "MT-OUT-DIAG-001 v1" : [ "不属于指定口径层级 'LV-INPATIENT'" ],
    "MT-OUT-DIAG-001 v2" : [ "不属于指定口径层级 'LV-INPATIENT'" ],
    "MT-IN-DIS-002 v1" : [ "未通过发布前校验规则：要求 caliber_text 不得包含 '待定'（第 11 行），实际取值为 '口径说明待定'" ]
  },
  "warnings" : [ ]
}
```

要看的三件事：

1. **`rejected` 与 `candidates` 分开** —— 被排除的口径写明**排除理由**，不是悄悄不返回；
2. **`status` 随候选带出** —— `PROPOSED` 的口径出现在候选里，但界面上不可直接确认发布；
3. **`rule.fingerprint`** —— 本次展开用了哪套规则、指纹是什么，可复现、可追责。

---

## 二、挂不上的列清单 `out/unmapped-columns.csv`

```
# 清单类型：挂不上的列（未挂载列清单，不含任何口径判定结果）
# view_name=v_stat_outpatient; threshold=0.55; unmapped=4; total_columns=6

view_name,col_ordinal,col_name,failure_code,failure_reason,attempted_paths,unmapped_reason,nearest_caliber_code,nearest_confidence,sample_shape,detail,target_code
v_stat_outpatient,1,科室,NO_CANDIDATE,该路径未产出任何候选,精确 未跑；别名 未跑；模式 未跑；已发布映射 未跑；模型 未跑,NO_HIT,,0.00,5 条样例，最长 9 字符,列 'v_stat_outpatient#1#科室' 在精确/别名/模式/已发布映射四条路径上均无候选,
v_stat_outpatient,4,退号冲销数,NO_CANDIDATE,该路径未产出任何候选,精确 未跑；别名 未跑；模式 未跑；已发布映射 未跑；模型 未跑,NO_HIT,,0.00,5 条样例，最长 2 字符,列 'v_stat_outpatient#4#退号冲销数' 在精确/别名/模式/已发布映射四条路径上均无候选,
v_stat_outpatient,5,医保支付金额,NO_CANDIDATE,该路径未产出任何候选,精确 未跑；别名 未跑；模式 未跑；已发布映射 未跑；模型 未跑,NO_HIT,,0.00,5 条样例，最长 9 字符,列 'v_stat_outpatient#5#医保支付金额' 在精确/别名/模式/已发布映射四条路径上均无候选,
v_stat_outpatient,6,备注,NO_CANDIDATE,该路径未产出任何候选,精确 未跑；别名 未跑；模式 未跑；已发布映射 未跑；模型 未跑,NO_HIT,,0.00,5 条样例，最长 5 字符,列 'v_stat_outpatient#6#备注' 在精确/别名/模式/已发布映射四条路径上均无候选,
```

要点：

- `attempted_paths` 逐条写明**哪几条路径跑了、结果如何**，「挂不上」永远是过程可见的结论，不是黑箱；
- `nearest_confidence` 是 `0.00` 而不是随便给个高分——没有近邻就写没有；
- `unmapped_reason` 区分 `NO_HIT`（没有候选）与「判定服务不可达」两类，**不把服务故障当成口径不存在**。

---

## 三、口径对照表 `out/caliber-ledger.csv`

`{base}/ledger/export.csv?view=v_stat_outpatient` 的完整内容（UTF-8 BOM，两段结构）：

```
# 统计口径对照表 · 一个视图一张表，逐列写明挂到了哪条口径（口径对照表本体）
# 视图=v_stat_outpatient；批次号=CSV:demo-header-v_stat_outpatient-batch-a.csv；已挂载=2 条；未挂载=4 条；阈值=0.55

口径编码,口径名称,口径原文摘要,生效期间,报表视图,列序号,列名,样例指纹,置信度,确认人,确认时间,当前状态
MT-OUT-DIAG-001,门诊诊断人次统计口径,在第 1 版基础上纳入互联网医院复诊人次，退号冲销改按挂号流水号逐条回冲。,2025-07-01 至 至今,v_stat_outpatient,2,门诊诊断人次统计口径,29f3d4422d36f55beaa40bd3e36cf538356ff5e5,0.95,信息科-演示账号,2026-10-11 20:25:11,已发布
MT-OUT-RX-001,门诊处方数统计口径,按收费成功且未退方的门诊处方计数，长处方按一张计；退回后重新收费的按新流水计。,2024-01-01 至 至今,v_stat_outpatient,3,门诊处方数统计口径,32c1de54f865afab5f6804d6f955e9241c0e925b,0.95,,,已发布

# 同表附片 · 挂不上的列（未挂载列清单，不含任何口径判定结果）
# 附片 4 行；其中尚未处置 4 行；本片不含任何口径判定结果

视图,列序号,列名,挂不上原因码,挂不上原因,最近候选口径（仅参考）,处置状态,处置人,处置时间,target_code
v_stat_outpatient,1,科室,NO_CANDIDATE,该路径未产出任何候选,无候选,尚未处置（等科室定去向）,,,
v_stat_outpatient,4,退号冲销数,NO_CANDIDATE,该路径未产出任何候选,无候选,尚未处置（等科室定去向）,,,
v_stat_outpatient,5,医保支付金额,NO_CANDIDATE,该路径未产出任何候选,无候选,尚未处置（等科室定去向）,,,
v_stat_outpatient,6,备注,NO_CANDIDATE,该路径未产出任何候选,无候选,尚未处置（等科室定去向）,,,
```

这张表拿去给科室开会就够用：

- 本体段逐列写明**挂到了哪条口径的哪一版**，带口径原文摘要与生效期间，接收方不用再回系统查；
- 附片段把**挂不上的列一起带出来**，标 `尚未处置（等科室定去向）`——不假装全部对齐；
- 头部注明批次号与阈值，换批次对不上时一眼看得出；
- 同一批次重复导出**逐字节一致**（已用 `cmp` 验证），可直接进版本库或附件存档。

---

## 四、SSE 推送 `out/sse-stream.txt`

`curl -N http://localhost:8080/api/events/stream` 的真实首两帧：

```
:connected

id:1
event:mapping-confirmed
data:{"seq":1,"type":"mapping-confirmed","clientId":"v_stat_outpatient#2","summary":"「门诊诊断人次统计口径」已确认到口径 MT-OUT-DIAG-001 v2","detail":{"idempotencyKey":"aedcd816f0f5efb16b0bbf09b6168116f1ec9150","rowVersion":1,"viewName":"v_stat_outpatient","colOrdinal":2,"caliberCode":"MT-OUT-DIAG-001","caliberVersion":2,"confirmedBy":"信息科-演示账号","colName":"门诊诊断人次统计口径"},"occurredAt":"2026-10-11T12:25:11.099016600Z","label":"确认结果","severity":"ok"}
```

要点：`id` 可作 `Last-Event-ID` 回传续接；`detail` 里带 `idempotencyKey` 与 `rowVersion`，**推送出去的结果和写回落地的是同一条**，不是另算一份；`label` / `severity` 是给人看的界面文案与级别，程序侧读 `type` 与 `seq`。

---

## 五、脱敏与替身说明

- 上面的口径编码、列名、金额样例、批次号、时间戳均为**脱敏夹具**，不对应任何真实患者或真实科室报表；
- `tools/writeback_sink.py`、`tools/text_file_server.py` 是本机演示与截图用的协议替身，**不是最终对接方式**；
- 院内接入请按 README「对接现有系统」表配置三条对接面与对应环境变量凭据位。