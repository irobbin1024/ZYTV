#!/usr/bin/env bash
# 检查电视能不能做「遥控器语音键 → ZYTV 语音输入」：
#   1. 电视上有没有可供第三方 App 调用的语音识别服务
#   2. 遥控器语音键发出的是什么按键、会不会被系统语音助手先截走
# 用法：bash tools/voice-check.sh [电视IP]
set -u
cd "$(dirname "$0")/.."
IP="${1:-$(cat .tv-ip 2>/dev/null)}"
[ -z "$IP" ] && { echo "请带上电视 IP：bash tools/voice-check.sh 192.168.1.50"; exit 1; }
[[ "$IP" == *:* ]] || IP="$IP:5555"
SDK="$(grep -E '^sdk.dir=' local.properties 2>/dev/null | cut -d= -f2- || true)"
ADB="adb"; [ -n "$SDK" ] && [ -x "$SDK/platform-tools/adb" ] && ADB="$SDK/platform-tools/adb"
A() { "$ADB" -s "$IP" shell "$@" 2>/dev/null | tr -d '\r'; }
"$ADB" connect "$IP" >/dev/null 2>&1

echo "== 设备"
for p in ro.product.brand ro.product.manufacturer ro.product.model ro.build.version.release ro.build.version.sdk; do
  echo "  $p = $(A getprop $p)"
done

echo; echo "== 语音识别服务（android.speech.RecognitionService）"
A pm query-services -a android.speech.RecognitionService | grep -E "ServiceInfo|packageName|name=" | sed 's/^/  /' | head -20
echo "  系统默认：$(A settings get secure voice_recognition_service)"
echo "  语音助手：$(A settings get secure assistant)"

echo; echo "== 系统语音输入界面（RECOGNIZE_SPEECH）"
A pm query-activities -a android.speech.action.RECOGNIZE_SPEECH | grep -E "packageName|name=" | sed 's/^/  /' | head -10

echo; echo "== 按键测试：先在电视上打开 ZYTV，然后在 12 秒内按两三下遥控器上的「语音键」"
"$ADB" -s "$IP" logcat -c 2>/dev/null
"$ADB" -s "$IP" shell getevent -l > /tmp/zytv-getevent.txt 2>/dev/null &
GE=$!
sleep 12
kill $GE 2>/dev/null; wait $GE 2>/dev/null
echo "  底层按键（getevent）："
grep "EV_KEY" /tmp/zytv-getevent.txt | awk '{print "    " $2, $3}' | sort | uniq -c | head -15
echo "  前台窗口：$(A dumpsys window | grep -m1 mCurrentFocus | sed 's/^ *//')"
echo "  系统日志里的相关记录："
"$ADB" -s "$IP" logcat -d 2>/dev/null | grep -iE "KEYCODE_(SEARCH|VOICE|ASSIST)|voice|assist|speech" | tail -12 | sed 's/^/    /'
echo; echo "把上面全部输出发给 Claude。"
