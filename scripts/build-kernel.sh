#!/usr/bin/env bash
# 从上游源码构建 libfbserver.so（Android arm64 / PIE），本地与 GitHub Actions 共用这一份。
#
#   ./scripts/build-kernel.sh [输出路径]
#
# 环境变量:
#   FB_REPO       上游仓库（默认 https://github.com/filebrowser/filebrowser.git）
#   FB_REF        上游 tag/分支/commit（默认 v2.63.23）
#   FB_VERSION    -X ldflags 里的版本号（默认与 FB_REF 相同，保持与原产物一致）
#   FB_SRC_DIR    直接复用已有源码树，不克隆（本地调内核时用）
#   SKIP_FRONTEND 1 = 不跑 pnpm/vite，复用源码树里现成的 frontend/dist
#   WORK_DIR      克隆目录（默认 <repo>/.kernel-build/src）
#
# 为什么要自己编：上游 release 的 Linux 二进制是 ET_EXEC（非 PIE），Android 直接拒绝执行。
# 必须 GOOS=android -buildmode=pie，Go 才会给它 64KB 段对齐和 /system/bin/linker64 解释器。
# CGO_ENABLED=0 足够（filebrowser 的存储层是纯 Go 的 bbolt），因此 CI 不需要 NDK。
#
# 前端 vite 构建在手机上约 15 分钟、CI 上约 2 分钟；结果只跟上游源码和下面的补丁有关，
# 工作流会按补丁哈希缓存最终产物，正常情况不会重复跑。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/app/src/main/jniLibs/arm64-v8a/libfbserver.so}"
FB_REPO="${FB_REPO:-https://github.com/filebrowser/filebrowser.git}"
FB_REF="${FB_REF:-v2.63.23}"
FB_VERSION="${FB_VERSION:-$FB_REF}"
PATCH="$ROOT/kernel/filebrowser-preview-empty-png.patch"
WORK_DIR="${WORK_DIR:-$ROOT/.kernel-build/src}"

# 输出路径转绝对：后面要 cd 进上游源码目录，相对路径会写错地方
mkdir -p "$(dirname "$OUT")"
OUT="$(cd "$(dirname "$OUT")" && pwd)/$(basename "$OUT")"

log() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }

# ---------- 1. 源码 ----------
if [ -n "${FB_SRC_DIR:-}" ]; then
  SRC="$FB_SRC_DIR"
  [ -d "$SRC" ] || { echo "FB_SRC_DIR 不存在: $SRC" >&2; exit 1; }
  log "复用源码树 $SRC"
else
  SRC="$WORK_DIR"
  log "克隆 $FB_REPO @ $FB_REF"
  rm -rf "$SRC"
  mkdir -p "$(dirname "$SRC")"
  git clone --depth 1 --branch "$FB_REF" "$FB_REPO" "$SRC"
fi

# ---------- 2. 本仓库对内核的唯一改动 ----------
log "应用补丁 kernel/filebrowser-preview-empty-png.patch"
if git -C "$SRC" apply --check "$PATCH" 2>/dev/null; then
  git -C "$SRC" apply "$PATCH"
  echo "已应用"
elif git -C "$SRC" apply --reverse --check "$PATCH" 2>/dev/null; then
  echo "补丁已在源码树里，跳过"
else
  echo "补丁无法应用（上游源码变了？），拒绝继续" >&2
  exit 1
fi

# ---------- 3. 前端产物（go:embed 进二进制） ----------
if [ "${SKIP_FRONTEND:-0}" = "1" ]; then
  log "跳过前端构建（SKIP_FRONTEND=1）"
else
  log "构建前端（pnpm install + vite build）"
  command -v pnpm >/dev/null || { echo "缺 pnpm" >&2; exit 1; }
  command -v node >/dev/null || { echo "缺 node" >&2; exit 1; }
  (
    cd "$SRC/frontend"
    pnpm install --frozen-lockfile
    # 走 vite 直接构建，跳过 vue-tsc 类型检查——AGENTS.md 记录的既有命令
    ./node_modules/.bin/vite build
  )
fi
[ -f "$SRC/frontend/dist/index.html" ] || {
  echo "frontend/dist 不完整，go:embed 会失败" >&2
  exit 1
}

# ---------- 4. 交叉编译 ----------
log "编译 libfbserver.so（GOOS=android GOARCH=arm64）"
mkdir -p "$(dirname "$OUT")"
(
  cd "$SRC"
  CGO_ENABLED=0 GOOS=android GOARCH=arm64 \
    go build -buildmode=pie -trimpath \
    -ldflags="-s -w -X github.com/filebrowser/filebrowser/v2/version.Version=$FB_VERSION" \
    -o "$OUT" .
)

# ---------- 5. 校验 ----------
log "校验产物"
[ -s "$OUT" ] || { echo "go build 没有产出 $OUT" >&2; exit 1; }
file "$OUT" || true
# PIE + Android 解释器：Go 的 -buildmode=pie 会在头部写 INTERP=/system/bin/linker64
if ! LC_ALL=C grep -a -q -m1 '/system/bin/linker64' "$OUT"; then
  echo "产物不是 Android PIE（找不到 /system/bin/linker64），拒绝使用" >&2
  exit 1
fi
SIZE=$(wc -c <"$OUT")
[ "$SIZE" -gt 20000000 ] || { echo "产物只有 $SIZE 字节，疑似缺少前端资源" >&2; exit 1; }
echo "大小: $SIZE 字节"
if command -v sha256sum >/dev/null; then sha256sum "$OUT"; fi
