#!/usr/bin/env bash
# ZYTV 构建环境一键准备（macOS，Apple 芯片 / Intel 都行）
#
# 做的事（已经装好的会自动跳过）：
#   1. JDK 17+          —— 优先用机器上已有的；没有就用 Homebrew 装 Temurin，没有 Homebrew 就直接下载
#   2. Android SDK      —— 优先用 Android Studio 的 ~/Library/Android/sdk；没有就装命令行工具
#                          再装 platform-tools（adb）、platforms;android-37、build-tools
#   3. local.properties —— 写入 sdk.dir
#   4. 国内网络优化      —— Gradle 发行包走腾讯镜像、Maven 依赖走阿里云镜像（可用 --no-mirror 关掉）
#   5. 试编译一次        —— 产出 app/build/outputs/apk/debug/app-debug.apk（可用 --no-build 跳过）
#
# 用法（在项目根目录）：
#   bash tools/setup-mac.sh
#   bash tools/setup-mac.sh --no-mirror --no-build
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

USE_MIRROR=1
DO_BUILD=1
for a in "$@"; do
  case "$a" in
    --no-mirror) USE_MIRROR=0 ;;
    --no-build) DO_BUILD=0 ;;
    *) echo "未知参数：$a"; exit 1 ;;
  esac
done

say()  { printf "\n\033[1;38;5;208m==> %s\033[0m\n" "$*"; }
ok()   { printf "    \033[32m✓\033[0m %s\n" "$*"; }
warn() { printf "    \033[33m!\033[0m %s\n" "$*"; }

ARCH="$(uname -m)"   # arm64 / x86_64
ZYTV_HOME="$HOME/.zytv"
mkdir -p "$ZYTV_HOME"

# ---------------------------------------------------------------- 1. JDK
say "1/5 检查 JDK（需要 17 或更高）"
JAVA_HOME_FOUND=""
java_major() { "$1/bin/java" -version 2>&1 | awk -F'"' '/version/ {print $2}' | cut -d. -f1; }
if /usr/libexec/java_home -v 17+ >/dev/null 2>&1; then
  JAVA_HOME_FOUND="$(/usr/libexec/java_home -v 17+)"
elif [ -x "$ZYTV_HOME/jdk/Contents/Home/bin/java" ]; then
  JAVA_HOME_FOUND="$ZYTV_HOME/jdk/Contents/Home"
fi
if [ -z "$JAVA_HOME_FOUND" ]; then
  if command -v brew >/dev/null 2>&1; then
    say "用 Homebrew 安装 Temurin JDK 21（会要求输入开机密码）"
    brew install --cask temurin@21 || brew install --cask temurin
    JAVA_HOME_FOUND="$(/usr/libexec/java_home -v 17+)"
  else
    say "没有 Homebrew，直接下载 Temurin JDK 21 到 $ZYTV_HOME/jdk"
    JARCH=$([ "$ARCH" = "arm64" ] && echo aarch64 || echo x64)
    curl -fL --retry 3 -o "$ZYTV_HOME/jdk.tar.gz" \
      "https://api.adoptium.net/v3/binary/latest/21/ga/mac/$JARCH/jdk/hotspot/normal/eclipse"
    rm -rf "$ZYTV_HOME/jdk" && mkdir -p "$ZYTV_HOME/jdk"
    tar -xzf "$ZYTV_HOME/jdk.tar.gz" -C "$ZYTV_HOME/jdk" --strip-components=1
    rm -f "$ZYTV_HOME/jdk.tar.gz"
    JAVA_HOME_FOUND="$ZYTV_HOME/jdk/Contents/Home"
  fi
fi
export JAVA_HOME="$JAVA_HOME_FOUND"
export PATH="$JAVA_HOME/bin:$PATH"
ok "JAVA_HOME=${JAVA_HOME}（Java $(java_major "$JAVA_HOME")）"

# ---------------------------------------------------------------- 2. Android SDK
say "2/5 检查 Android SDK"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] && [ -f local.properties ]; then
  SDK="$(grep -E '^sdk.dir=' local.properties | cut -d= -f2- || true)"
fi
[ -z "$SDK" ] && [ -d "$HOME/Library/Android/sdk" ] && SDK="$HOME/Library/Android/sdk"
[ -z "$SDK" ] && SDK="$HOME/Library/Android/sdk"
mkdir -p "$SDK"

SDKMANAGER=""
for c in "$SDK/cmdline-tools/latest/bin/sdkmanager" "$SDK"/cmdline-tools/*/bin/sdkmanager; do
  [ -x "$c" ] && SDKMANAGER="$c" && break
done
if [ -z "$SDKMANAGER" ]; then
  say "安装 Android 命令行工具（约 150 MB）"
  TMPZ="$ZYTV_HOME/cmdline-tools.zip"
  curl -fL --retry 3 -o "$TMPZ" "https://dl.google.com/android/repository/commandlinetools-mac-13114758_latest.zip"
  rm -rf "$SDK/cmdline-tools/latest" "$ZYTV_HOME/ct"
  mkdir -p "$SDK/cmdline-tools" "$ZYTV_HOME/ct"
  unzip -q "$TMPZ" -d "$ZYTV_HOME/ct"
  mv "$ZYTV_HOME/ct/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm -rf "$TMPZ" "$ZYTV_HOME/ct"
  SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
fi
ok "sdk.dir=$SDK"

say "接受 SDK 许可并安装 platform-tools / android-37 / build-tools"
yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
"$SDKMANAGER" --sdk_root="$SDK" --install "platform-tools" "platforms;android-37" "build-tools;36.0.0" \
  | grep -v '^\[=*' || true
[ -x "$SDK/platform-tools/adb" ] && ok "adb：$SDK/platform-tools/adb" || warn "adb 没装上，稍后重跑本脚本"

# ---------------------------------------------------------------- 3. local.properties
say "3/5 写入 local.properties"
touch local.properties
if grep -q '^sdk.dir=' local.properties; then
  sed -i '' "s#^sdk.dir=.*#sdk.dir=$SDK#" local.properties
else
  echo "sdk.dir=$SDK" >> local.properties
fi
ok "$(grep '^sdk.dir=' local.properties)"

# ---------------------------------------------------------------- 4. 镜像
say "4/5 网络（国内镜像：$([ $USE_MIRROR = 1 ] && echo 开 || echo 关)）"
if [ "$USE_MIRROR" = 1 ]; then
  # Gradle 发行包：官方地址在国内常年龟速。换腾讯镜像，文件和 SHA256 校验值完全相同
  if ! curl -fsI -m 6 https://services.gradle.org/distributions/ >/dev/null 2>&1; then
    sed -i '' 's#https\\://services.gradle.org/distributions/#https\\://mirrors.cloud.tencent.com/gradle/#' \
      gradle/wrapper/gradle-wrapper.properties
    ok "Gradle 发行包改走腾讯镜像（官方地址 6 秒内连不上）"
  else
    ok "Gradle 官方地址可达，不改"
  fi
  # Maven 依赖：阿里云镜像（settings.gradle.kts 里已经为这个 init 脚本预留了位置）
  INIT="$HOME/.gradle/init.d/aliyun-mirrors.gradle"
  if [ ! -f "$INIT" ]; then
    mkdir -p "$(dirname "$INIT")"
    cat > "$INIT" <<'EOF'
// ZYTV setup-mac.sh 生成：阿里云镜像排在最前（settings 里声明的官方仓库仍在后面兜底）
// beforeSettings 时仓库列表还是空的，这里先加进去，就天然排在 settings.gradle.kts 声明的仓库前面
def mirrors = [
    'https://maven.aliyun.com/repository/google',
    'https://maven.aliyun.com/repository/public',
    'https://maven.aliyun.com/repository/gradle-plugin',
]
beforeSettings { settings ->
    [settings.pluginManagement.repositories, settings.dependencyResolutionManagement.repositories].each { repos ->
        mirrors.each { u -> repos.maven { it.url = u } }
    }
}
EOF
    ok "已写入 $INIT"
  else
    ok "已有 ${INIT}，不覆盖"
  fi
fi

# ---------------------------------------------------------------- 5. 试编译
if [ "$DO_BUILD" = 1 ]; then
  say "5/5 试编译 Debug 包（第一次要下载 Gradle 和依赖，5–15 分钟）"
  chmod +x gradlew
  ./gradlew :app:assembleDebug --console=plain
  APK="app/build/outputs/apk/debug/app-debug.apk"
  if [ -f "$APK" ]; then
    ok "编译成功：$ROOT/${APK}（$(du -h "$APK" | cut -f1)）"
  fi
else
  say "5/5 已跳过试编译"
fi

cat <<EOF

────────────────────────────────────────────────────────
环境准备好了。以后新开终端，先执行（或加到 ~/.zshrc）：

  export JAVA_HOME="$JAVA_HOME"
  export PATH="\$JAVA_HOME/bin:$SDK/platform-tools:\$PATH"

装到电视：
  bash tools/install-tv.sh 电视的IP
────────────────────────────────────────────────────────
EOF
