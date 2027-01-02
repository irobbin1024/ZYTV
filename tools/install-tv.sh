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
#   bash tools/install-tv.sh --allow-uninstall   # 覆盖安装失败（例如签名变了）时，明确允许卸载重装
#                                                #   会先尽量备份应用数据，装完再恢复；不加这个参数绝不会自动卸载
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

say()  { printf "\n\033[1;38;5;208m==> %s\033[0m\n" "$*"; }
die()  { printf "\n\033[31m✗ %s\033[0m\n" "$*"; exit 1; }

IP=""
BUILD=1
BUILD_ONLY=0
RELEASE=0
ALLOW_UNINSTALL=0
FLAVOR_ARGS=()
for a in "$@"; do
  case "$a" in
    --no-build) BUILD=0 ;;
    --build-only|-b) BUILD_ONLY=1 ;;
    --release) RELEASE=1; FLAVOR_ARGS=(-Pzytv.release=true) ;;
    --allow-uninstall|--force-reinstall) ALLOW_UNINSTALL=1 ;;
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
IP_ONLY="${IP%:5555}"
echo "$IP_ONLY" > "$LAST_IP_FILE"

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

PKG="com.zytv.client"

say "安装 ZYTV（$(du -h "$APK" | cut -f1)）"
INSTALL_OUT=""
# -r 覆盖安装；-d 允许版本号比电视上已装的低（否则测旧分支时会触发卸载重装）
if INSTALL_OUT="$("$ADB" -s "$IP" install -r -d "$APK" 2>&1)"; then
  printf '%s\n' "$INSTALL_OUT"
else
  printf '%s\n' "$INSTALL_OUT"
  # 覆盖安装失败时绝不能悄悄卸载旧版：adb uninstall 会清掉 /data/data 下的全部配置、
  # 片源、媒体库、追剧收藏和播放进度。这里先说明原因；只有明确加 --allow-uninstall 才卸载重装。
  if printf '%s' "$INSTALL_OUT" | grep -qiE 'UPDATE_INCOMPATIBLE|signatures do not match|INCONSISTENT_CERTIFICATES'; then
    echo "    原因：电视上已装的 ZYTV 和这个 APK 签名不一致（INSTALL_FAILED_UPDATE_INCOMPATIBLE）。"
    echo "    常见触发：换了电脑 / 重装系统后 ~/.android/debug.keystore 重新生成了；"
    echo "              装过别人用别的签名打的包；debug 包和用别的 keystore 签的包混装。"
    echo "    想保留数据继续覆盖：找回原来的 ~/.android/debug.keystore 再编译；或者先同步/记好配置。"
  elif printf '%s' "$INSTALL_OUT" | grep -qiE 'VERSION_DOWNGRADE'; then
    echo "    原因：这个 APK 的版本号比电视上已装的低（INSTALL_FAILED_VERSION_DOWNGRADE）。"
  elif printf '%s' "$INSTALL_OUT" | grep -qiE 'INSUFFICIENT_STORAGE|NO_SPACE'; then
    echo "    原因：电视存储空间不足（INSTALL_FAILED_INSUFFICIENT_STORAGE）。"
  else
    echo "    覆盖安装失败，原因见上面的 adb 输出。"
  fi
  if [ "$ALLOW_UNINSTALL" != 1 ]; then
    echo "    为了不丢配置，脚本不会自动卸载旧版（电视上的 ZYTV 和数据都还在）。"
    echo "    确认要「卸载旧版 → 装新版」时，明确加 --allow-uninstall 重试："
    echo "      bash tools/install-tv.sh $IP_ONLY --no-build --allow-uninstall"
    echo "      （会先尽量用 run-as 备份应用数据，装完再恢复；只有 debuggable 包能备份）"
    die "已取消安装（未改动电视上的 ZYTV）"
  fi

  # 用户明确允许卸载：先备份应用数据（debug 包 debuggable，可用 run-as），再卸载 / 安装 / 恢复
  BACKUP="$ROOT/app/build/tv-data-backup.tar"
  mkdir -p "$(dirname "$BACKUP")"
  HAD_BACKUP=0
  if "$ADB" -s "$IP" shell run-as "$PKG" true >/dev/null 2>&1; then
    echo "    备份电视上的 ZYTV 应用数据…"
    if "$ADB" -s "$IP" exec-out run-as "$PKG" sh -c "cd /data/data/$PKG && tar cf - shared_prefs files databases no_backup 2>/dev/null || true" > "$BACKUP" && [ -s "$BACKUP" ]; then
      HAD_BACKUP=1
      echo "    已备份：$BACKUP（$(du -h "$BACKUP" | cut -f1)）"
    else
      rm -f "$BACKUP"
      echo "    没备份到应用数据（继续卸载会丢原有配置）"
    fi
  else
    echo "    当前安装包不是 debuggable（或系统不支持 run-as），无法自动备份；继续卸载会丢原有配置"
  fi
  echo "    卸载旧版…"
  "$ADB" -s "$IP" uninstall "$PKG" >/dev/null || true
  echo "    安装新版…"
  "$ADB" -s "$IP" install "$APK" || die "卸载后重新安装失败，请检查 APK 是否有效"
  if [ "$HAD_BACKUP" = 1 ]; then
    echo "    恢复应用数据…"
    if "$ADB" -s "$IP" shell "run-as $PKG sh -c 'cd /data/data/$PKG && tar xf -'" < "$BACKUP"; then
      echo "    数据已恢复（备份文件仍保留在 $BACKUP）"
    else
      echo "    自动恢复失败，备份文件还在：$BACKUP"
    fi
  fi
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
