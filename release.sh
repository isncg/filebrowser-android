#!/data/data/com.termux/files/usr/bin/bash
# 发版一条命令搞定：
#   升版本号 -> 本地编一遍（编不过就不发） -> 提交 version.properties -> 打 tag -> push
# push 之后 .github/workflows/build.yml 会在 GitHub 上重新编译并自动创建 Release。
#
# 用法:  ./release.sh            # patch +1（默认）
#        ./release.sh minor      # 次版本 +1
#        ./release.sh major      # 主版本 +1
#
# 注意: 本地这个 APK 只是「编译验证」，正式发布的包由 Actions 产出（同一个 commit、同一个内核补丁）。
set -euo pipefail
cd "$(dirname "$0")"

BUMP="${1:-patch}"
case "$BUMP" in
  major|minor|patch) ;;
  *) echo "用法: ./release.sh [patch|minor|major]（默认 patch）"; exit 1 ;;
esac

BRANCH="$(git rev-parse --abbrev-ref HEAD)"
[ "$BRANCH" = "main" ] || { echo "当前在 $BRANCH，发版请在 main 上"; exit 1; }
[ -z "$(git status --porcelain)" ] || { echo "工作区不干净，先提交或 stash："; git status --short; exit 1; }

python3 scripts/bump-version.py "$BUMP"
VER="$(python3 scripts/bump-version.py show)"
CODE="$(sed -n 's/^code=//p' version.properties)"

echo "==> 本地编译验证 v$VER (versionCode=$CODE)"
./build.sh none

echo "==> 提交 + 打 tag v$VER"
git add version.properties
git commit -m "release: v$VER ($CODE)"
git tag -a "v$VER" -m "文件浏览器 $VER"
git push origin main
git push origin "v$VER"

echo
echo "已推送 v$VER，GitHub Actions 正在编译并创建 Release："
echo "  https://github.com/$(git remote get-url origin | sed -E 's#.*github\.com[:/]([^/]+/[^/.]+)(\.git)?#\1#')/actions"
