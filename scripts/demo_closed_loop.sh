#!/usr/bin/env bash
# 一条真实闭环的完整回放：表头扫描 → 待确认 → 人工确认 → 主数据三段写回 → 已发布 → 导出对照表。
#
# 每一行都是对运行中的服务真实发出的 HTTP 请求；全部输出 tee 到 round 根目录的 logs/，
# 便于事后核对「截图里那一屏当时到底发生了什么」。
#
# 前置（两条都由环境变量给，代码里没有任何默认地址或默认口令）：
#   DICT_HEADER_CSV      脱敏表头文件（取仓库内留存的样例：
#                        src/main/resources/sample-data/headers/outpatient-stat-header.csv；
#                        运行期产物统一写到 $OUT，仓库不预置）
#   DICT_WRITE_BASE_URL  院内主数据写回端点基址（本轮指向 tools/writeback_sink.py 起的本地承接替身）
#   DICT_WRITE_TOKEN     写回凭据，从环境变量读，不落代码、不进仓库
set -u

BASE="${BASE:-http://127.0.0.1:8080}"
VIEW="${VIEW:-v_stat_outpatient}"
OUT="${OUT:-out}"
HERE="$(cd "$(dirname "$0")" && pwd)"

echo "===== 0. 运行配置（凭据位只显示是否已配置，不打印值）"
echo "BASE=$BASE  VIEW=$VIEW"
echo "DICT_HEADER_CSV=${DICT_HEADER_CSV:-<未配置>}"
echo "DICT_WRITE_BASE_URL=${DICT_WRITE_BASE_URL:-<未配置>}"
echo "DICT_WRITE_TOKEN=${DICT_WRITE_TOKEN:+<已配置，值不打印>}"

echo
echo "===== 1. SSE 通道：后台挂一条事件流，随后跑完整个闭环"
curl -sN -m 25 -H 'Accept: text/event-stream' "$BASE/api/events/stream" > "$OUT/sse-stream.txt" &
SSE_PID=$!
sleep 2
echo "SSE 首帧："
head -c 120 "$OUT/sse-stream.txt"; echo
echo "SSE 状态："
curl -sS "$BASE/api/events/status"; echo

echo
echo "===== 2. 首页与运行摘要"
curl -sS -o /dev/null -w "GET /                       -> http=%{http_code}\n" "$BASE/"
curl -sS -o /dev/null -w "GET /runtime                -> http=%{http_code}\n" "$BASE/runtime"
echo "运行摘要："
curl -sS "$BASE/runtime/summary"; echo

echo
echo "===== 3. 主屏候选口径集（本批列挂到了哪条口径）"
curl -sS -o "$OUT/main.html" -w "GET /main/expand -> http=%{http_code}  bytes=%{size_download}\n" \
  "$BASE/main/expand?view=$VIEW&request=%E9%97%A8%E8%AF%8A%E6%AC%A1%E5%9D%87%E8%B4%B9%E7%94%A8%E6%8C%89%E5%B9%B4%E9%BE%84%E6%AE%B5%E6%8B%86"
sed -n '/本批列数/,/口径库基准日/p' "$OUT/main.html" | sed 's/<[^>]*>/ /g' | tr -s ' \n' ' \n' | grep -v '^ *$' | head -5

echo
echo "===== 4. 确认前：待确认列表"
curl -sS -o "$OUT/confirm-before.html" -w "GET /confirm -> http=%{http_code}\n" "$BASE/confirm?view=$VIEW"
sed -n '/待确认映射（本批待人工复核/p' "$OUT/confirm-before.html" | sed 's/<[^>]*>/ /g' | tr -s ' ' ' '

echo
echo "===== 5. 人工确认第一条（POST /confirm/confirm），触发主数据三段写回"
# 中文表单值一律走「写临时文件 + curl --data-urlencode name@文件」：
# MSYS/Windows 会把命令行参数按 ANSI 码页转一道，curl 直接收中文会把请求体写成
# 本地代码页，院内服务收到的是乱码。走文件则按文件原始 UTF-8 字节编码。
printf '信息科-演示账号' > "$OUT/_by.txt"
printf '演示批次甲，人工核对样例后确认' > "$OUT/_desc.txt"
printf '计数' > "$OUT/_sem.txt"
COL_NAME="$(grep -o 'name="colName" value="[^"]*"' "$OUT/confirm-before.html" | head -1 | sed 's/.*value="//; s/"$//')"
COL_ORD="$(grep -o 'name="colOrdinal" value="[^"]*"' "$OUT/confirm-before.html" | head -1 | sed 's/.*value="//; s/"$//')"
CAL_CODE="$(grep -o 'name="caliberCode" value="[^"]*"' "$OUT/confirm-before.html" | head -1 | sed 's/.*value="//; s/"$//')"
CAL_VER="$(grep -o 'name="caliberVersion" value="[^"]*"' "$OUT/confirm-before.html" | head -1 | sed 's/.*value="//; s/"$//')"
ROW_VER="$(grep -o 'name="rowVersion" value="[^"]*"' "$OUT/confirm-before.html" | head -1 | sed 's/.*value="//; s/"$//')"
FP="$(grep -o 'name="sampleFingerprint" value="[^"]*"' "$OUT/confirm-before.html" | head -1 | sed 's/.*value="//; s/"$//')"
echo "待确认第一条：列=$COL_NAME 口径=$CAL_CODE v$CAL_VER"
printf '%s' "$COL_NAME" > "$OUT/_row_name.txt"
curl -sS -o "$OUT/confirm-after.html" -w "POST /confirm/confirm -> http=%{http_code}\n" \
  --data-urlencode "view=$VIEW" \
  --data-urlencode "colOrdinal=$COL_ORD" \
  --data-urlencode "colName@$OUT/_row_name.txt" \
  --data-urlencode "sampleFingerprint=$FP" \
  --data-urlencode "caliberCode=$CAL_CODE" \
  --data-urlencode "caliberVersion=$CAL_VER" \
  --data-urlencode "confirmedBy@$OUT/_by.txt" \
  --data-urlencode "rowVersion=$ROW_VER" \
  --data-urlencode "fieldName@$OUT/_row_name.txt" \
  --data-urlencode "semanticType@$OUT/_sem.txt" \
  --data-urlencode "description@$OUT/_desc.txt" \
  "$BASE/confirm/confirm"
grep -o '<div class="notice[^"]*"[^>]*>[^<]*' "$OUT/confirm-after.html" | sed 's/<[^>]*>//g'
echo "（colName 从确认页 hidden 输入按原始 UTF-8 字节取出后落盘，见 $OUT/_row_name.txt）"

echo
echo "===== 6. 确认后：待确认列表与已发布片"
sed -n '/待确认映射（本批待人工复核/p;/已发布映射（本视图已发布/p' "$OUT/confirm-after.html" | sed 's/<[^>]*>/ /g' | tr -s ' ' ' '

echo
echo "===== 7. 导出口径对照表（UTF-8 BOM，逐字节可复现）"
curl -sS -D "$OUT/ledger-headers.txt" -o "$OUT/caliber-ledger.csv" -w "GET /ledger/export.csv -> http=%{http_code}  bytes=%{size_download}\n" \
  "$BASE/ledger/export.csv?view=$VIEW"
grep -i 'content-disposition' "$OUT/ledger-headers.txt"
head -5 "$OUT/caliber-ledger.csv"

echo
echo "===== 8. 挂不上的列清单导出"
curl -sS -o "$OUT/unmapped-columns.csv" -w "GET /unmapped/export.csv -> http=%{http_code}  bytes=%{size_download}\n" \
  "$BASE/unmapped/export.csv?view=$VIEW"
head -4 "$OUT/unmapped-columns.csv"

echo
echo "===== 9. 变更影响清单页"
curl -sS -o "$OUT/impact.html" -w "GET /impact -> http=%{http_code}\n" "$BASE/impact?caliber=$CAL_CODE"
sed -n '/<body/,$p' "$OUT/impact.html" | sed 's/<[^>]*>/|/g' | tr -s '|' '|' | grep -v '^|$' | head -25

echo
echo "===== 10. SSE 事件流回收（本闭环期间推送到页面上的事件）"
wait $SSE_PID 2>/dev/null
cat "$OUT/sse-stream.txt"
echo "===== 闭环结束"
