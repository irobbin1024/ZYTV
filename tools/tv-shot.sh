#!/usr/bin/env bash
# 截电视当前画面，存到 docs/adb-shot.png（.gitignore 已忽略 docs/adb-*.png），顺带记下当前界面和 ZYTV 版本
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT"
IP="${1:-$(cat .tv-ip 2>/dev/null || true)}"; [ -n "$IP" ] || { echo "用法：bash tools/tv-shot.sh 电视IP"; exit 1; }
[[ "$IP" == *:* ]] || IP="$IP:5555"
SDK="$(grep -E '^sdk.dir=' local.properties 2>/dev/null | cut -d= -f2- || true)"
ADB="adb"; [ -n "$SDK" ] && [ -x "$SDK/platform-tools/adb" ] && ADB="$SDK/platform-tools/adb"
"$ADB" connect "$IP" >/dev/null 2>&1 || true
"$ADB" -s "$IP" exec-out screencap -p > docs/adb-shot.png
{
  echo "time: $(date '+%F %T')"
  echo "focus: $("$ADB" -s "$IP" shell dumpsys window 2>/dev/null | grep -m1 -E 'mCurrentFocus|mFocusedApp' | tr -d '\r')"
  echo "zytv: $("$ADB" -s "$IP" shell dumpsys package com.zytv.client 2>/dev/null | grep -m2 -E 'versionName|lastUpdateTime' | tr -d '\r' | xargs)"
  echo "dpadtv: $("$ADB" -s "$IP" shell pm list packages 2>/dev/null | grep -c dpadtv | tr -d '\r') 个旧版 DpadTV"
  echo "wm size: $("$ADB" -s "$IP" shell wm size | tr -d '\r') / $("$ADB" -s "$IP" shell wm density | tr -d '\r')"
} > docs/adb-shot.txt
echo "已保存：docs/adb-shot.png（$(du -h docs/adb-shot.png | cut -f1)）"; cat docs/adb-shot.txt
