#!/data/data/com.termux/files/usr/bin/bash
# 统一构建入口：提升版本号 -> 编译 -> 把 APK 复制到手机「下载」目录
#
# 用法:  ./build.sh [patch|minor|major|none]
#   patch  默认。每次构建都只升构建版本号（日常迭代、修 bug 都用它）
#   minor  提升次版本（仅在明确要求时用）
#   major  提升主版本（仅在明确要求时用）
#   none   只构建，不动版本号
#
# 注意：Android 的 versionCode 由 version.properties 里的 code 字段单独维护，
#       每次构建 +1，永不随版本号回落，否则覆盖安装会被系统拒绝。
set -euo pipefail
cd "$(dirname "$0")"

BUMP="${1:-patch}"
case "$BUMP" in
  major|minor|patch|none) ;;
  *) echo "用法: ./build.sh [patch|minor|major|none]（默认 patch）"; exit 1 ;;
esac

python3 - "$BUMP" <<'PY'
import sys, re, pathlib
bump = sys.argv[1]
p = pathlib.Path("version.properties")
text = p.read_text(encoding="utf-8")
vals = {k: int(v) for k, v in re.findall(r'^(major|minor|patch|code)=(\d+)$', text, re.M)}

if bump == "major":
    vals["major"] += 1; vals["minor"] = 0; vals["patch"] = 0
elif bump == "minor":
    vals["minor"] += 1; vals["patch"] = 0
elif bump == "patch":
    vals["patch"] += 1

# versionCode 每次构建都前进一位，不受版本号重置影响
if bump != "none":
    vals["code"] += 1

new = re.sub(r'^(major|minor|patch|code)=\d+$',
             lambda m: f"{m.group(1)}={vals[m.group(1)]}", text, flags=re.M)
p.write_text(new, encoding="utf-8")
print(f"版本: {vals['major']}.{vals['minor']}.{vals['patch']}  (versionCode={vals['code']})")
PY

gradle assembleDebug

APK=app/build/outputs/apk/debug/app-debug.apk
AAPT="$HOME/android-sdk/build-tools/36.1.0/aapt2"
BADGING="$("$AAPT" dump badging "$APK")"
VER="$(printf '%s\n' "$BADGING" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p" | head -1)"
CODE="$(printf '%s\n' "$BADGING" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" | head -1)"

DST="/storage/emulated/0/Download/FileBrowserAndroid-${VER}-debug.apk"
if cp "$APK" "$DST" 2>/dev/null; then
  echo "已复制: $DST"
  md5sum "$DST"
  # 只保留最新一版：文件选择器按名字排序，留着旧包容易被装回去
  find /storage/emulated/0/Download -maxdepth 1 -name 'FileBrowserAndroid-*.apk' \
       ! -name "$(basename "$DST")" -delete 2>/dev/null || true
  echo "已清理旧安装包"
else
  echo "复制到下载目录失败，APK 在: $(pwd)/$APK"
fi
echo "versionName=$VER versionCode=$CODE"
