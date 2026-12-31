#!/usr/bin/env bash
# 发布新版本到 GitHub Release（github.com/irobbin1024/ZYTV）。
# 电视 / 手机上的 ZYTV 启动时检查这里，有新版本会提示「立即更新」，下载 APK 后直接覆盖安装。
#
# 用法：
#   bash tools/release.sh            # 次版本号 +1（2.0.0 → 2.1.0）
#   bash tools/release.sh patch      # 修订号 +1（2.1.0 → 2.1.1）
#   bash tools/release.sh major      # 主版本号 +1（2.1.0 → 3.0.0）
#   bash tools/release.sh 2.3.0      # 指定版本号
#   加 --force：跳过「这个提交在电视上装过没有」的检查
#
# 做的事：改 versionName / versionCode → 编译（不带「测试版」字样）→ 提交并打 tag
#        → 推到 origin 的 main → 创建 Release、上传 dist/ZYTV-<版本>.apk，更新说明取上次发布以来的提交标题
#
# 需要：gh 命令行（brew install gh）并已登录（gh auth login）。
# 签名：和 install-tv.sh 一样用这台 Mac 的调试签名，所以电视上已装的 ZYTV 能直接覆盖更新。
#       换电脑发布会换签名，电视上就只能卸载重装 —— 一直用这台 Mac 发布。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

say()  { printf "\n\033[1;38;5;208m==> %s\033[0m\n" "$*"; }
die()  { printf "\n\033[31m✗ %s\033[0m\n" "$*"; exit 1; }

REPO="irobbin1024/ZYTV"
GRADLE="app/build.gradle.kts"

FORCE=0
ARG="minor"
for a in "$@"; do
  case "$a" in
    --force|-f) FORCE=1 ;;
    *) ARG="$a" ;;
  esac
done

command -v gh >/dev/null 2>&1 || die "没装 gh：brew install gh，然后 gh auth login"
gh auth status >/dev/null 2>&1 || die "gh 还没登录：先执行 gh auth login"
[ -z "$(git status --porcelain --untracked-files=no)" ] || die "有未提交的改动，先提交再发布"

# 发布前先在电视上试过：install-tv.sh 装成功后会把提交号写进 .last-install
HEAD_SHA="$(git rev-parse HEAD)"
TESTED="$(cat .last-install 2>/dev/null || true)"
if [ "$FORCE" != 1 ] && [ "$TESTED" != "$HEAD_SHA" ]; then
  printf "\n\033[33m!! 当前提交 %s 还没在电视上装过（上次装的是 %s）。\033[0m\n" "${HEAD_SHA:0:7}" "${TESTED:0:7}"
  echo "   建议先：bash tools/install-tv.sh  在电视上试一遍，再来发布。"
  printf "   仍然发布？(y/N) "
  read -r yn
  case "$yn" in y|Y|yes) ;; *) die "已取消" ;; esac
fi

CUR="$(grep -m1 -E 'versionName *= *"' "$GRADLE" | sed -E 's/.*"([^"]+)".*/\1/')"
CODE="$(grep -m1 -E 'versionCode *= *[0-9]+' "$GRADLE" | sed -E 's/[^0-9]*([0-9]+).*/\1/')"
[ -n "$CUR" ] && [ -n "$CODE" ] || die "没从 ${GRADLE} 里读到版本号"
MA="$(echo "$CUR" | cut -d. -f1)"; MI="$(echo "$CUR" | cut -d. -f2)"; PA="$(echo "$CUR" | cut -d. -f3)"
MI="${MI:-0}"; PA="${PA:-0}"

case "$ARG" in
  major) NEW="$((MA + 1)).0.0" ;;
  minor) NEW="${MA}.$((MI + 1)).0" ;;
  patch) NEW="${MA}.${MI}.$((PA + 1))" ;;
  [0-9]*) NEW="$ARG" ;;
  *) die "参数只能是 major / minor / patch 或具体版本号（比如 2.3.0）" ;;
esac
TAG="v${NEW}"
NEWCODE=$((CODE + 1))
git rev-parse -q --verify "refs/tags/${TAG}" >/dev/null && die "${TAG} 已经存在"

# 更新说明：上一个已发布 tag 以来的提交标题（去掉 release 提交本身）
PREV="$(git tag --list 'v*' --sort=-v:refname | head -1)"
if [ -n "$PREV" ]; then RANGE="${PREV}..HEAD"; else RANGE="HEAD"; fi
NOTES="$(git log --pretty='- %s' "$RANGE" | grep -v '^- release:' | head -40 || true)"
[ -n "$NOTES" ] || NOTES="- 例行更新"

say "发布 ${CUR} → ${NEW}（versionCode ${CODE} → ${NEWCODE}）"
printf '%s\n' "$NOTES"

# 编译失败时把版本号改回去
trap 'git checkout -- "$GRADLE" 2>/dev/null || true' ERR
sed -i '' -E "s/versionName = \"[^\"]+\"/versionName = \"${NEW}\"/" "$GRADLE"
sed -i '' -E "s/versionCode = [0-9]+/versionCode = ${NEWCODE}/" "$GRADLE"

if [ -z "${JAVA_HOME:-}" ]; then
  if /usr/libexec/java_home -v 17+ >/dev/null 2>&1; then export JAVA_HOME="$(/usr/libexec/java_home -v 17+)";
  elif [ -d "$HOME/.zytv/jdk/Contents/Home" ]; then export JAVA_HOME="$HOME/.zytv/jdk/Contents/Home"; fi
fi

say "编译 ${TAG}"
./gradlew :app:assembleDebug -Pzytv.release=true --console=plain
APK="app/build/outputs/apk/debug/app-debug.apk"
[ -f "$APK" ] || die "编译结束但没找到 ${APK}"
mkdir -p dist
OUT="dist/ZYTV-${NEW}.apk"
cp "$APK" "$OUT"
trap - ERR

# 更新检查的备用通道：仓库里的 release/latest.json（App 连不上 GitHub API 时经 jsDelivr 读它）
APK_SIZE="$(stat -f%z "$OUT" 2>/dev/null || wc -c < "$OUT" | tr -d ' ')"
mkdir -p release
TAG="$TAG" APK_SIZE="$APK_SIZE" REPO="$REPO" NOTES="$NOTES" OUTNAME="$(basename "$OUT")" python3 - <<'PY' > release/latest.json || die "生成 release/latest.json 失败（需要 python3）"
import json, os
tag = os.environ["TAG"]; repo = os.environ["REPO"]
print(json.dumps({
    "tag": tag,
    "notes": os.environ["NOTES"],
    "url": f"https://github.com/{repo}/releases/tag/{tag}",
    "apk": f"https://github.com/{repo}/releases/download/{tag}/{os.environ['OUTNAME']}",
    "size": int(os.environ["APK_SIZE"]),
}, ensure_ascii=False, indent=2))
PY
git add release/latest.json

say "提交并打 tag ${TAG}"
git commit -q -am "release: ${TAG}"
git tag -a "$TAG" -m "ZYTV ${TAG}"

say "推到 GitHub（origin main）"
git push origin "HEAD:main" || die "推送失败（远端 main 比本地新？先 git pull --rebase origin main）"
git push origin "$TAG"

say "创建 Release 并上传安装包"
NOTES_FILE="$(mktemp -t zytv-notes)"
{
  printf '%s\n\n' "$NOTES"
  printf '安装：电视上的 ZYTV 启动时会提示更新；也可以下载下面的 APK 用 U 盘安装。\n'
} > "$NOTES_FILE"
gh release create "$TAG" "$OUT" --repo "$REPO" --title "ZYTV ${TAG}" --notes-file "$NOTES_FILE"
rm -f "$NOTES_FILE"
# 让 jsDelivr 马上换成新的 latest.json（否则 CDN 缓存最多 12 小时）
curl -s -m 15 "https://purge.jsdelivr.net/gh/${REPO}@main/release/latest.json" >/dev/null 2>&1 || true

say "完成：https://github.com/${REPO}/releases/tag/${TAG}"
echo "  安装包：${OUT}（$(du -h "$OUT" | cut -f1)）"
echo "  已装 ZYTV 的设备下次启动会提示更新"
