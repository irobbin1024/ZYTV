#!/usr/bin/env bash
# 把电视上 ZYTV 的运行日志拉到 Mac 上（工程的 run-logs/ 目录），或者实时看。
#
# 用法：
#   bash tools/tv-logs.sh                # 拉取全部日志文件（最近 8 次启动）到 run-logs/<时间>/
#   bash tools/tv-logs.sh -f             # 实时看（Ctrl+C 退出）；等价于 adb logcat -s ZYTV
#   bash tools/tv-logs.sh -f player      # 实时看，只看某个分类（player / net / lib / mcp / voice / perf …）
#   bash tools/tv-logs.sh --warn         # 拉取后只列出警告和错误
#   bash tools/tv-logs.sh 192.168.1.50   # 指定电视 IP（默认用 install-tv.sh 记住的那个）
#
# 每行的格式：时间 级别(D/I/W/E) 分类 [线程] 内容。地址里的口令、Key 已经打码。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

say()  { printf "\n\033[1;38;5;208m==> %s\033[0m\n" "$*"; }
die()  { printf "\n\033[31m✗ %s\033[0m\n" "$*"; exit 1; }

PKG="com.zytv.client"
REMOTE="/sdcard/Android/data/${PKG}/files/logs"
IP=""
FOLLOW=0
FILTER=""
WARN=0
for a in "$@"; do
  case "$a" in
    -f|--follow) FOLLOW=1 ;;
    --warn) WARN=1 ;;
    -*) die "未知参数：${a}" ;;
    *.*.*.*|*:*) IP="$a" ;;
    *) FILTER="$a" ;;
  esac
done

LAST_IP_FILE="${ROOT}/.tv-ip"
[ -z "$IP" ] && [ -f "$LAST_IP_FILE" ] && IP="$(cat "$LAST_IP_FILE")"
[ -z "$IP" ] && die "请带上电视的 IP，例如：bash tools/tv-logs.sh 192.168.1.50"
[[ "$IP" == *:* ]] || IP="${IP}:5555"

SDK="$(grep -E '^sdk.dir=' local.properties 2>/dev/null | cut -d= -f2- || true)"
ADB="adb"
[ -n "$SDK" ] && [ -x "${SDK}/platform-tools/adb" ] && ADB="${SDK}/platform-tools/adb"
command -v "$ADB" >/dev/null 2>&1 || die "找不到 adb，先运行：bash tools/setup-mac.sh"

say "连接电视 ${IP}"
"$ADB" connect "$IP" >/dev/null 2>&1 || true
STATE=""
for i in $(seq 1 20); do
  STATE="$("$ADB" devices | awk -v d="$IP" '$1==d {print $2}')"
  [ "$STATE" = "device" ] && break
  [ "$STATE" = "unauthorized" ] && [ "$i" = 1 ] && echo "    电视上弹出了「允许 USB 调试吗？」—— 勾选「一律允许」后按确定"
  "$ADB" connect "$IP" >/dev/null 2>&1 || true
  sleep 1
done
[ "$STATE" = "device" ] || die "连不上 ${IP}（状态：${STATE:-无}）。检查电视的「网络调试」是否打开"
A=("$ADB" -s "$IP")

if [ "$FOLLOW" = 1 ]; then
  say "实时日志${FILTER:+（只看 ${FILTER}）}，Ctrl+C 退出"
  if [ -n "$FILTER" ]; then
    "${A[@]}" logcat -v time -s ZYTV:V | grep --line-buffered -E "\[${FILTER}\]"
  else
    "${A[@]}" logcat -v time -s ZYTV:V
  fi
  exit 0
fi

OUT="run-logs/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

say "拉取运行日志"
COUNT=0
if "${A[@]}" shell "ls ${REMOTE}/run-*.log" >/dev/null 2>&1; then
  if ! "${A[@]}" pull "${REMOTE}/." "$OUT/" >/dev/null 2>&1; then
    # 部分系统不让 adb 直接读 Android/data：用调试包的 run-as 以应用身份打包出来
    "${A[@]}" exec-out run-as "$PKG" sh -c "cd ${REMOTE} && tar -cf - run-*.log" | tar -xf - -C "$OUT" || true
  fi
  COUNT="$(ls "$OUT"/run-*.log 2>/dev/null | wc -l | tr -d ' ')"
fi
# 外部目录拿不到时，ZYTV 会写在应用私有目录 files/logs
if [ "$COUNT" = "0" ]; then
  if "${A[@]}" shell run-as "$PKG" ls files/logs 2>/dev/null | grep -q "run-"; then
    "${A[@]}" exec-out run-as "$PKG" sh -c "cd files/logs && tar -cf - run-*.log" | tar -xf - -C "$OUT" 2>/dev/null || true
    COUNT="$(ls "$OUT"/run-*.log 2>/dev/null | wc -l | tr -d ' ')"
    [ "$COUNT" != "0" ] && echo "    （从应用私有目录 files/logs 读到）"
  fi
fi
[ "$COUNT" = "0" ] && die "电视上没有运行日志：ZYTV 装的是带日志的版本吗？先打开一次 ZYTV 再试"
echo "    ${COUNT} 个文件（每次启动一个）："
for f in $(ls -r "$OUT"/run-*.log); do
  W="$(grep -cE '^[0-9-]+ [0-9:.]+ W ' "$f" || true)"
  E="$(grep -cE '^[0-9-]+ [0-9:.]+ E ' "$f" || true)"
  echo "      $(basename "$f")  $(wc -l < "$f" | tr -d ' ') 行 · 警告 ${W} · 错误 ${E}"
done

NEWEST="$(ls "$OUT"/run-*.log | sort | tail -1)"
if [ "$WARN" = 1 ]; then
  say "最新一次启动的警告和错误"
  grep -E '^[0-9-]+ [0-9:.]+ [WE] ' "$NEWEST" | tail -80 || echo "    （没有）"
else
  say "最新一次启动的最后 30 行"
  tail -30 "$NEWEST"
fi

say "完成：${ROOT}/${OUT}"
echo "    把这个目录告诉 Claude 就能分析（工程文件夹已连接，直接能读到）"
