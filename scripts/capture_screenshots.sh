#!/usr/bin/env bash
# 采集 docs/screenshots/ 下的实测截图：全部是真实运行页面的渲染结果，没有后期绘制。
#
#   · 三张界面图直接打运行中的服务（/main/expand、/confirm、/impact）
#   · 一张导出件图：先把 /ledger/export.csv 的真实响应落到 out/，再用
#     tools/text_file_server.py 以 text/plain 原样吐回去，让浏览器按字节显示
#     （浏览器对 .csv 默认走下载、不会渲染，截图拍不到）
#
# 依赖：服务已在 $BASE 上运行；先跑 scripts/demo_closed_loop.sh 生成 out/ 下的产物。
set -eu

BASE="${BASE:-http://127.0.0.1:8080}"
VIEW="${VIEW:-v_stat_outpatient}"
CALIBER="${CALIBER:-MT-OUT-DIAG-001}"
OUT_DIR="${OUT_DIR:-docs/screenshots}"
TEXT_PORT="${TEXT_PORT:-18099}"
CHROME="${CHROME:-/c/Program Files/Google/Chrome/Application/chrome.exe}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
# Chrome 是 Windows 原生程序，--screenshot 只认 Windows 绝对路径
WIN_ROOT="$(cygpath -m "$ROOT")"

mkdir -p "$OUT_DIR" out

echo "== 1/4 主屏候选口径集"
"$CHROME" --headless=new --disable-gpu --hide-scrollbars --virtual-time-budget=4000 \
  --window-size=1500,1500 --screenshot="$WIN_ROOT/$OUT_DIR/main-candidate-set.png" \
  "$BASE/main/expand?view=$VIEW&request=%E9%97%A8%E8%AF%8A%E6%AC%A1%E5%9D%87%E8%B4%B9%E7%94%A8%E6%8C%89%E5%B9%B4%E9%BE%84%E6%AE%B5%E6%8B%86"

echo "== 2/4 确认后待确认列表"
"$CHROME" --headless=new --disable-gpu --hide-scrollbars --virtual-time-budget=4000 \
  --window-size=1500,1700 --screenshot="$WIN_ROOT/$OUT_DIR/confirm-pending-after-confirm.png" \
  "$BASE/confirm?view=$VIEW"

echo "== 3/4 变更影响清单"
"$CHROME" --headless=new --disable-gpu --hide-scrollbars --virtual-time-budget=4000 \
  --window-size=1500,1400 --screenshot="$WIN_ROOT/$OUT_DIR/impact-change-list.png" \
  "$BASE/impact?caliber=$CALIBER"

echo "== 4/4 导出口径对照表片段（真实导出件按字节渲染）"
curl -sS -o out/caliber-ledger.csv "$BASE/ledger/export.csv?view=$VIEW"
python tools/text_file_server.py --port "$TEXT_PORT" --dir out &
TEXT_PID=$!
sleep 2
"$CHROME" --headless=new --disable-gpu --hide-scrollbars --virtual-time-budget=4000 \
  --window-size=1500,780 --screenshot="$WIN_ROOT/$OUT_DIR/ledger-export-fragment.png" \
  "http://127.0.0.1:$TEXT_PORT/caliber-ledger.csv"
kill "$TEXT_PID" 2>/dev/null || true

echo
echo "== 产出"
ls -l "$OUT_DIR"