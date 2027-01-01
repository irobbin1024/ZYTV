#!/usr/bin/env bash
# 把电视上 ZYTV 的闪退记录拉到 Mac 上（工程的 crash-logs/ 目录），方便分析原因、修复。
#
# 用法：
#   bash tools/tv-crash.sh            # 拉取闪退记录 + 系统 crash 日志（电视 IP 用 install-tv.sh 记住的那个）
#   bash tools/tv-crash.sh 192.168.1.50
#   bash tools/tv-crash.sh --clear    # 拉完后清掉电视上的记录（下次只看新的）
#
# 拉到的东西：
#   crash-logs/<时间>/crash-*.txt     ZYTV 自己写的闪退报告（现场、最近操作、调用栈、系统退出原因、logcat）
#   crash-logs/<时间>/logcat-crash.txt 系统 crash 缓冲区（原生崩溃的回溯在这里）
#   crash-logs/<时间>/device.txt       电视型号、系统版本、ZYTV 版本、内存
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

say()  { printf "\n\033[1;38;5;208m==> %s\033[0m\n" "$*"; }
die()  { printf "\n\033[31m✗ %s\033[0m\n" "$*"; exit 1; }

PKG="com.zytv.client"
REMOTE="/sdcard/Android/data/${PKG}/files/crash"
IP=""
CLEAR=0
for a in "$@"; do
  case "$a" in
    --clear) CLEAR=1 ;;
    -*) die "未知参数：${a}" ;;
    *) IP="$a" ;;
  esac
done

LAST_IP_FILE="${ROOT}/.tv-ip"
[ -z "$IP" ] && [ -f "$LAST_IP_FILE" ] && IP="$(cat "$LAST_IP_FILE")"
[ -z "$IP" ] && die "请带上电视的 IP，例如：bash tools/tv-crash.sh 192.168.1.50"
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

OUT="crash-logs/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

say "拉取 ZYTV 闪退报告"
COUNT=0
if "${A[@]}" shell "ls ${REMOTE}/crash-*.txt" >/dev/null 2>&1; then
  if "${A[@]}" pull "${REMOTE}/." "$OUT/" >/dev/null 2>&1; then
    :
  else
    # 部分系统不让 adb 直接读 Android/data：用调试包的 run-as 以应用身份打包出来
    "${A[@]}" exec-out run-as "$PKG" sh -c "cd ${REMOTE} && tar -cf - crash-*.txt" | tar -xf - -C "$OUT" || true
  fi
  COUNT="$(ls "$OUT"/crash-*.txt 2>/dev/null | wc -l | tr -d ' ')"
fi
# 外部目录拿不到时，ZYTV 会写在应用私有目录 files/crash：用调试包的 run-as 读出来
if [ "$COUNT" = "0" ]; then
  if "${A[@]}" shell run-as "$PKG" ls files/crash 2>/dev/null | grep -q "crash-"; then
    "${A[@]}" exec-out run-as "$PKG" sh -c "cd files/crash && tar -cf - crash-*.txt" | tar -xf - -C "$OUT" 2>/dev/null || true
    COUNT="$(ls "$OUT"/crash-*.txt 2>/dev/null | wc -l | tr -d ' ')"
    [ "$COUNT" != "0" ] && echo "    （从应用私有目录 files/crash 读到）"
  fi
fi
echo "    ${COUNT} 份报告"
if [ "$COUNT" = "0" ]; then
  echo "    电视上两个位置都没有报告。现场排查："
  echo "      外部目录：$("${A[@]}" shell ls -la ${REMOTE} 2>&1 | tr -d '\r' | head -3)"
  echo "      私有目录：$("${A[@]}" shell run-as "$PKG" ls -la files/crash 2>&1 | tr -d '\r' | head -3)"
fi

say "系统 crash 日志与设备信息"
"${A[@]}" logcat -d -b crash -v threadtime > "${OUT}/logcat-crash.txt" 2>/dev/null || true
# Java 层闪退（FATAL EXCEPTION）和 ANR 在 main / system 缓冲区里：只留和 ZYTV 有关的
"${A[@]}" logcat -d -b main,system -v threadtime 2>/dev/null \
  | grep -E "FATAL EXCEPTION|AndroidRuntime|ANR in ${PKG}|${PKG}.*(died|crash)|am_crash|am_anr|lowmemorykiller.*${PKG}" \
  > "${OUT}/logcat-zytv.txt" || true
{
  echo "型号：$("${A[@]}" shell getprop ro.product.manufacturer | tr -d '\r') $("${A[@]}" shell getprop ro.product.model | tr -d '\r')"
  echo "系统：Android $("${A[@]}" shell getprop ro.build.version.release | tr -d '\r')（API $("${A[@]}" shell getprop ro.build.version.sdk | tr -d '\r')）"
  echo "芯片：$("${A[@]}" shell getprop ro.board.platform | tr -d '\r') · $("${A[@]}" shell getprop ro.product.cpu.abilist | tr -d '\r')"
  echo "ZYTV：$("${A[@]}" shell dumpsys package "$PKG" | grep -m1 versionName | tr -d '\r' | sed 's/^ *//')"
  echo
  echo "—— 内存 ——"
  "${A[@]}" shell cat /proc/meminfo 2>/dev/null | head -5 | tr -d '\r'
  echo
  echo "—— 硬件解码器 ——"
  "${A[@]}" shell dumpsys media.player 2>/dev/null | grep -iE "decoder|omx|c2\." | head -40 | tr -d '\r' || true
} > "${OUT}/device.txt" 2>/dev/null || true
echo "    logcat-crash.txt：$(wc -l < "${OUT}/logcat-crash.txt" | tr -d ' ') 行"

if [ "$COUNT" != "0" ]; then
  say "报告摘要（新的在前）"
  for f in $(ls -r "$OUT"/crash-*.txt); do
    T="$(grep -m1 '^时间：' "$f" | cut -d： -f2-)"
    K="$(grep -m1 '^类型：' "$f" | cut -d： -f2-)"
    N="$(grep -m1 '^片名：' "$f" | cut -d： -f2- || true)"
    echo "    ${T}  ${K}  ${N}"
  done
fi

if [ "$CLEAR" = 1 ] && [ "$COUNT" != "0" ]; then
  "${A[@]}" shell "rm -f ${REMOTE}/crash-*.txt" 2>/dev/null \
    || "${A[@]}" shell run-as "$PKG" sh -c "rm -f ${REMOTE}/crash-*.txt" || true
  echo "    已清掉电视上的记录"
fi

say "完成：${ROOT}/${OUT}"
echo "    把这个目录告诉 Claude 就能分析（工程文件夹已连接，直接能读到）"
echo "    闪退前更完整的运行日志：bash tools/tv-logs.sh"
