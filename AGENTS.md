# FileBrowser 服务器（Android GUI 壳）

把 filebrowser（Go 写法的网页文件管理器）打包进 Android App：原生界面配服务器参数，前台服务跑内核，点一下用系统浏览器浏览文件。App 自己不内嵌 WebView。不用再开 Termux 敲命令。

- 内核：filebrowser v2.63.23（Apache-2.0），aarch64 PIE 构建，单个 36.8 MB
- 壳：Java + framework UI（无 AndroidX 依赖），minSdk 26 / targetSdk 34
- 产物：`app-debug.apk`，17 MB（arm64-v8a 单 ABI）

## 版本号规则

`主版本.次版本.补丁版本`，唯一数据源是根目录 `version.properties`，`app/build.gradle` 读取它：

| 位置 | 何时 +1 | 说明 |
|---|---|---|
| 主版本 major | 仅在明确要求时 | 架构升级 |
| 次版本 minor | 仅在明确要求时 | 新增功能 |
| 构建版本 patch | **每次构建默认 +1** | 日常迭代、修 bug 都用它 |

`versionCode` 由 `version.properties` 的 `code` 字段单独维护，每次构建 +1，**永不随版本号回落**——否则覆盖安装会被系统拒绝（`INSTALL_FAILED_VERSION_DOWNGRADE`）。当前基线：`0.0.24` / code 10826。

`version.properties` 的唯一修改入口是 `scripts/bump-version.py`（`build.sh`、`release.sh`、CI 都调它）：
`python3 scripts/bump-version.py patch|minor|major|none` 升版本，`... show` 只打印当前 `X.Y.Z`。

除用户明确要求 `minor` / `major` 外，**一律只用 `./build.sh`（patch）**，功能增删也一样走 patch。

一律用脚本构建，它会先提升版本号再编译，并把 APK 复制到手机下载目录：

```sh
./build.sh          # 构建版本 +1（默认，日常都用它）
./build.sh none     # 只构建，不动版本号（重新出同一版本时用）
./build.sh minor    # 次版本 +1（明确要求时才用）
./build.sh major    # 主版本 +1（明确要求时才用）
```

App 主页页脚会显示当前的 `版本 X.Y.Z (versionCode)`。

## 构建

```sh
cd ~/android-apps/FileBrowserAndroid
gradle assembleDebug                      # 约 30 秒（增量）
ls -l app/build/outputs/apk/debug/app-debug.apk
```

⚠️ 必须在 Termux 里用 `gradle`（不是 wrapper）。`gradle.properties` 里的
`android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2` 是必需的：
Google Maven 的 arm64 aapt2 在 bionic 上跑不起来。

仓库里也提交了 Gradle wrapper（`gradlew` + `gradle/wrapper/`，固定 Gradle 9.6.0），
但那**只给 GitHub Actions 用**：CI 的 x86_64 runner 直接删掉 `gradle.properties` 里那行
aapt2 override、用官方 aapt2 构建。本地跑 `./gradlew` 反而会因为
`services.gradle.org` 在这台机器上不通而卡在下载发行包。

## 安装

```sh
termux-open ~/android-apps/FileBrowserAndroid/app/build/outputs/apk/debug/app-debug.apk
```

安装后第一次打开：

1. 点底部提示条 → 授予「所有文件访问权限」（不给就只能浏览 App 私有目录）
2. 点「启动服务」→ 会自动生成 16 位管理员密码并弹窗
3. 主页「管理员账号」卡片：用户名/密码可分别「复制」，密码默认打码、点「显示」才明文（也可一键复制账号+密码）
4. 点「浏览器打开」→ 系统浏览器打开当前地址（仅本机模式为 `http://127.0.0.1:端口/`；局域网模式显示网卡实际拿到的 IP：优先 WiFi/热点，只有 5G 时显示蜂窝地址），管理员密码已自动放进剪贴板，粘贴即可登录（浏览器里登录一次后自己会记住）
5. 「设置」里可改端口、监听范围、根目录（内置选择器可直接进任意目录，不受系统「保护隐私」限制）、缩略图、开机自启、管理员密码

## 架构

```
MainActivity / SettingsActivity / LogActivity   ← 原生界面
        │ SharedPreferences（端口/根目录/密码…）
        ▼
ServerService（前台服务 + 通知 + WakeLock + 崩溃重启）
        │ ProcessBuilder
        ▼
$nativeLibraryDir/libfbserver.so  ← APK 里的 jniLibs/arm64-v8a/libfbserver.so
        │ 监听 127.0.0.1:8080（默认）
        ▼
系统浏览器 ←→  HTTP 页面（App 只负责把 URL 用 ACTION_VIEW 抛给浏览器）
```

关键点：Android 10+ 禁止执行 App 可写目录里的文件（W^X），所以二进制必须走
`jniLibs` → 安装时释放到 `/data/app/.../lib/arm64/`（只读、可执行），
配合 `android:extractNativeLibs="true"` + `packaging.jniLibs.useLegacyPackaging = true`。

## 运行时行为

| 场景 | 行为 |
|---|---|
| 首次启动 | `config init` + `users add <管理员> <密码> --perm.admin --scope /` |
| 改密码后重启 | `users update <管理员> --password <新密码>` |
| 进程崩溃 | 5 分钟内最多自动重启 3 次，日志里有退出码 |
| 停止 | 发 SIGTERM，6 秒不退出则 SIGKILL |
| 日志 | stdout/stderr 合并进内存环形缓冲（800 行），「运行日志」实时显示 |

默认命令行：

```
libfbserver.so -d <filesDir>/filebrowser.db -r <root> -p <port> -a 127.0.0.1 --disableExec=true
```

局域网模式下 `-a 0.0.0.0` 并追加 `--tokenExpirationTime=12h`。

## 安全默认值

- 默认只监听 `127.0.0.1`，外部设备连不上；开「局域网」需自己在设置里切
- `--disableExec=true` 写死，界面没有开关（filebrowser 的命令执行是已知漏洞重灾区）
- 管理员密码由 App 生成或用户指定，最短 12 位（filebrowser 自身策略）
- 内核上游已于 2026-09 归档：**不要把它暴露到公网**，局域网也建议只放可接受风险的数据

## 换内核

```sh
# 0) 一条命令：克隆上游 v2.63.23 + 打本仓库补丁 + 编前端 + 交叉编译（CI 走的就是这条路）
./scripts/build-kernel.sh                     # 输出到 app/src/main/jniLibs/arm64-v8a/libfbserver.so
FB_SRC_DIR=../fb-src SKIP_FRONTEND=1 ./scripts/build-kernel.sh   # 复用已有源码树，跳过 15 分钟的前端构建

# 1) 用 Termux 仓库里已编译好的（含前端资源）
pkg install filebrowser
cp $PREFIX/bin/filebrowser app/src/main/jniLibs/arm64-v8a/libfbserver.so

# 2) 或自己编（需要前端产物；GOPROXY 用 goproxy.cn，proxy.golang.org 不通）
cd ../fb-src/frontend && pnpm install && pnpm build
cd .. && GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -buildmode=pie \
  -ldflags="-s -w" -o ../FileBrowserAndroid/app/src/main/jniLibs/arm64-v8a/libfbserver.so .
```

内核二进制不进仓库（36 MB），CI 每次按 `kernel/*.patch` 的哈希缓存编好的产物，
补丁或脚本一变才重编。`scripts/build-kernel.sh` 结束前会校验产物里有
`/system/bin/linker64` 解释器（PIE 检查）且大小 > 20 MB（否则说明前端没 embed 进去）。

自建时注意：官方 Linux release 是 ET_EXEC（非 PIE），Android 直接拒绝执行；
必须 `-buildmode=pie` 且 `GOOS=android`（Go 会给 64KB 段对齐，兼容 16KB 页设备）。

## 本仓库对内核的唯一改动

`fb-src/http/preview.go`：图片解码失败时不再回 500，而是回一张 1×1 透明 PNG。

- 起因：抖音等 App 存下来的图常是 HEIC 容器却叫 `.png`。Go 侧只有 jpeg/png/gif/bmp/tiff
  解码器，`image.DecodeConfig` 认不出 HEIC，`/api/preview/thumb|big` 对每个文件回一次
  `500 image: unknown format: unsupported image format`，一进图片目录就刷满日志。
- 处理：`handleImagePreview` 里捕获 `img.ErrUnsupportedFormat` / `img.ErrImageTooLarge`，
  调 `writeEmptyPreview()` 返回占位 PNG。**不碰用户文件**：不改名、不转码、不落缓存。
- 实测：这批 16 个假 .png 现在 200 + 68 B PNG；真 JPEG/PNG 缩略图照旧生成（15 KB）。
- 重建命令（补丁后）：

```sh
cd ../fb-src/frontend && pnpm install --frozen-lockfile && ./node_modules/.bin/vite build
cd .. && GOOS=android GOARCH=arm64 CGO_ENABLED=1 go build -buildmode=pie \
  -ldflags="-s -w -X github.com/filebrowser/filebrowser/v2/version.Version=v2.63.23" \
  -o ../FileBrowserAndroid/app/src/main/jniLibs/arm64-v8a/libfbserver.so .
```

前端构建在这台机器上约 15 分钟（vite 8 + legacy 插件 + 手机 CPU），产物 ~2 MB 被打进 embed。


## GitHub Actions 与发版

`.github/workflows/build.yml` 三个 job：

| job | 触发 | 干什么 |
|---|---|---|
| `kernel` | 所有触发 | 按 `kernel/*.patch` + `scripts/build-kernel.sh` 的哈希查缓存；未命中才 setup-go/node + pnpm，从上游 v2.63.23 源码编 `libfbserver.so`，上传 artifact |
| `apk` | 需要 kernel | 取回内核塞进 `jniLibs`、装 SDK 组件（`platforms;android-34` + `build-tools;36.1.0`）、删掉 Termux 的 aapt2 override、`./gradlew assembleDebug`、校验 APK 里带着内核、改名 `FileBrowserAndroid-<版本>-debug.apk` + `SHA256SUMS.txt` |
| `release` | 只有 `v*` tag | 校验 tag 与 `version.properties` 一致 → `gh release create`（已存在则覆盖附件和说明），说明里自动列出上个 tag 以来的提交 |

发版就一条命令：

```sh
./release.sh          # patch +1；./release.sh minor|major 才是次/主版本
```

它做的事：升版本号 → `./build.sh none` 本地先编一遍（编不过就不发）→ 提交
`version.properties` → 打 annotated tag `vX.Y.Z` → push `main` 和 tag。
CI 接着编出正式包并自动建 Release。要重发同一个 tag，在 Actions 里 re-run 那个
workflow 即可（Release 已存在时会 `--clobber` 覆盖附件）。

CI 与本地的差异：

- **aapt2**：CI 用 Google Maven 的官方 x86_64 aapt2（工作流会删掉 gradle.properties 里那行 override）
- **Gradle**：CI 用 wrapper（9.6.0），本地用 `gradle`（wrapper 要下 services.gradle.org，这台机器不通）
- **Go 工具链钉死 `1.26.4`**（workflow 里的 `GO_VERSION`，也是内核缓存 key 的一部分）。
  go1.27 编出来的 android 二进制在 Termux 里直接执行时 argv 会多一个自身路径
  （官方工具链没有 Termux 版 Go 的 argv0 修正），表现为 `unknown command "<路径>"`。
  真机上 App 自己 exec 不经过 Termux 的兜底，但**换 Go 版本后必须真机启动一次服务确认**：
  装新包 → 点「启动服务」→ Termux 里 `curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/` 应返回 200。

排查 CI 失败的土办法（本机没有 GitHub token，日志下载要 admin 权限）：
`curl -s "https://api.github.com/repos/isncg/filebrowser-android/actions/runs/<id>/jobs"` 拿
`check_run_url`，再 `curl -s <check_run_url>/annotations` 就能读到 annotation；
工作流里内核/APK 两个构建步骤失败时会把日志尾部 12 行转成 annotation，就是为这个准备的。

## 目录

```
FileBrowserAndroid/
├── app/src/main/java/com/filebrowsergui/android/
│   ├── MainActivity.java      状态/启停/权限引导/密码弹窗
│   ├── SettingsActivity.java  端口、监听、根目录（SAF 选择）、密码、开关
│   ├── LogActivity.java       实时日志
│   ├── ServerService.java     前台服务、通知、WakeLock、重启
│   ├── ServerCore.java        进程管理、init 命令、崩溃策略、日志缓冲
│   ├── Prefs.java / Passwords.java / StorageUtil.java / BootReceiver.java
│   └── ...
└── app/src/main/jniLibs/arm64-v8a/libfbserver.so
```

## 已知限制

- 只有 arm64-v8a（其他 ABI 要再放一份二进制）
- 上架 Play 会被拒：打包可执行文件 + MANAGE_EXTERNAL_STORAGE 都违规
- Android 15 起 dataSync 前台服务有 6 小时上限（本机是 Android 14，暂不受影响）
- 密码保存在 App 私有 SharedPreferences（点「浏览器打开」时自动复制到剪贴板），换机/清除数据后需重设
- 登录、浏览、预览、下载全在浏览器里完成，App 不再提供内嵌网页界面；PDF 等文件由浏览器的下载 + 系统查看器处理
- **系统会冻结后台应用**（vivo/iQOO 尤其明显）：冻结期间浏览器请求全部挂起，表现为点目录没反应、切回 App 才恢复。App 能做的只有检测（主线程心跳断档 > 20 秒，写到 `Download/fbgui-freeze.txt` 并弹一次提示）和把用户送到系统「自启动 / 后台运行」页；电池优化白名单挡不住厂商自家的冻结，必须放行后台运行。
