#!/usr/bin/env bash
# 编译 ZYTV 并通过局域网 adb 装到电视上，装完直接启动。
#
# 电视上先打开（只需一次）：
#   设置 → 关于 → 连按「版本号」7 次开启开发者选项
#   → 开发者选项 → 打开「USB 调试」和「网络调试 / ADB 调试（无线）」
#   部分国产电视（小米 / 海信 / TCL / 当贝盒子）叫「ADB 调试」或「网络 ADB」。
#
# 用法：
#   bash tools/install-tv.sh 192.168.1.50        # 第一次带上电视 IP（会记住）
#   bash tools/install-tv.sh                     # 之后不用再输
#   bash tools/install-tv.sh 192.168.1.50 --release   # 装 release 包（页脚不带「测试版」）
#   bash tools/install-tv.sh --no-build          # 不重新编译，直接装上次的包
#   bash tools/install-tv.sh --build-only        # 只编译 APK，不连电视、不安装（可加 --release）
#                                                #   产物复制到 dist/ZYTV-<版本号>-debug.apk，方便拷 U 盘或发给别人
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

say()  { printf "\n\033[1;38;5;208m==> %s\033[0m\n" "$*"; }
die()  { printf "\n\033[31m✗ %s\033[0m\n" "$*"; exit 1; }

IP=""
BUILD=1
BUILD_ONLY=0
RELEASE=0
FLAVOR_ARGS=()
for a in "$@"; do
  case "$a" in
    --no-build) BUILD=0 ;;
    --build-only|-b) BUILD_ONLY=1 ;;
    --release) RELEASE=1; FLAVOR_ARGS=(-Pzytv.release=true) ;;
    -*) die "未知参数：$a" ;;
    *) IP="$a" ;;
  esac
done
[ "$BUILD_ONLY" = 1 ] && [ "$BUILD" = 0 ] && die "--build-only 和 --no-build 不能一起用"

# Java：优先 macOS 自带的 java_home，其次 setup-mac.sh 下载的 JDK
if [ -z "${JAVA_HOME:-}" ]; then
  if /usr/libexec/java_home -v 17+ >/dev/null 2>&1; then export JAVA_HOME="$(/usr/libexec/java_home -v 17+)";
  elif [ -d "$HOME/.zytv/jdk/Contents/Home" ]; then export JAVA_HOME="$HOME/.zytv/jdk/Contents/Home"; fi
fi
APK="app/build/outputs/apk/debug/app-debug.apk"

build_apk() {
  if [ "$RELEASE" = 1 ]; then say "编译（release 标记）"; else say "编译"; fi
  ./gradlew :app:assembleDebug ${FLAVOR_ARGS[@]+"${FLAVOR_ARGS[@]}"} --console=plain
  [ -f "$APK" ] || die "编译结束但没找到 ${APK}"
}

# ---------------------------------------------------------------- 只编译
if [ "$BUILD_ONLY" = 1 ]; then
  build_apk
  VER="$(grep -m1 -E 'versionName *= *"' app/build.gradle.kts | sed -E 's/.*"([^"]+)".*/\1/')"
  mkdir -p dist
  OUT="dist/ZYTV-${VER:-dev}-debug.apk"
  cp "$APK" "$OUT"
  say "完成"
  echo "    APK：$ROOT/${OUT}（$(du -h "$OUT" | cut -f1)）"
  echo "    装到电视：bash tools/install-tv.sh --no-build    或拷到 U 盘在电视上安装"
  exit 0
fi

LAST_IP_FILE="$ROOT/.tv-ip"
[ -z "$IP" ] && [ -f "$LAST_IP_FILE" ] && IP="$(cat "$LAST_IP_FILE")"
[ -z "$IP" ] && die "请带上电视的 IP，例如：bash tools/install-tv.sh 192.168.1.50（电视 设置 → 网络 里能看到）"
[[ "$IP" == *:* ]] || IP="$IP:5555"
echo "${IP%:5555}" > "$LAST_IP_FILE"

# adb：优先用 local.properties 里的 SDK，其次 PATH
SDK="$(grep -E '^sdk.dir=' local.properties 2>/dev/null | cut -d= -f2- || true)"
ADB="adb"
[ -n "$SDK" ] && [ -x "$SDK/platform-tools/adb" ] && ADB="$SDK/platform-tools/adb"
command -v "$ADB" >/dev/null 2>&1 || die "找不到 adb，先运行：bash tools/setup-mac.sh"

say "连接电视 $IP"
"$ADB" connect "$IP" || true
for i in $(seq 1 30); do
  STATE="$("$ADB" devices | awk -v d="$IP" '$1==d {print $2}')"
  [ "$STATE" = "device" ] && break
  if [ "$STATE" = "unauthorized" ]; then
    [ "$i" = 1 ] && echo "    电视上弹出了「允许 USB 调试吗？」—— 勾选「一律允许」后按确定（30 秒内）"
  elif [ -z "$STATE" ] || [ "$STATE" = "offline" ]; then
    "$ADB" connect "$IP" >/dev/null 2>&1 || true
  fi
  sleep 1
done
[ "$STATE" = "device" ] || die "连不上 ${IP}（状态：${STATE:-无}）。检查：电视和 Mac 同一网段、电视已开「网络调试」、IP 没写错"
echo "    已连接：$("$ADB" -s "$IP" shell getprop ro.product.model | tr -d '\r') · Android $("$ADB" -s "$IP" shell getprop ro.build.version.release | tr -d '\r')"

[ "$BUILD" = 1 ] && build_apk
[ -f "$APK" ] || die "没找到 ${APK}，先编译"

say "安装 ZYTV（$(du -h "$APK" | cut -f1)）"
if ! "$ADB" -s "$IP" install -r "$APK"; then
  echo "    覆盖安装失败（常见原因：电视上已有同包名、但签名不同的 ZYTV）→ 卸载旧版后重装"
  "$ADB" -s "$IP" uninstall com.zytv.client || true
  "$ADB" -s "$IP" install "$APK"
fi

# 记下装到电视上的是哪个提交：release.sh 用它确认「发布的版本在电视上试过」
if [ -z "$(git status --porcelain --untracked-files=no 2>/dev/null)" ]; then
  git rev-parse HEAD > "$ROOT/.last-install" 2>/dev/null || true
else
  echo "dirty" > "$ROOT/.last-install"
fi

say "启动"
"$ADB" -s "$IP" shell am start -n com.zytv.client/com.zytv.client.MainActivity >/dev/null
echo "    ZYTV 已在电视上打开。手机遥控：进「搜索」页扫右边的二维码。"
