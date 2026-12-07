# 文件浏览器

[filebrowser](https://github.com/filebrowser/filebrowser)（网页版文件管理器）的 Android 壳：把它的内核打包进 App，手机直接变成浏览器可访问的文件服务器。

## 说明

- 内核 filebrowser v2.63.23（Apache-2.0），上游已归档，不要暴露到公网
- 仅 arm64-v8a，Android 8.0 及以上
- 服务器参数在 App 里配，浏览/上传/下载都在系统浏览器里完成（App 不内嵌 WebView）

## 下载

到 [Releases](../../releases) 下载最新的 `FileBrowserAndroid-<版本>-debug.apk` 直接安装。
每个 release 附带 `SHA256SUMS.txt`，可用 `sha256sum -c` 校验。

## 构建

本地（Termux + gradle + android-sdk，细节见 AGENTS.md）：

```sh
./build.sh            # patch +1 后编译，并把 APK 复制到手机「下载」目录
./build.sh none       # 只编译，不动版本号
```

GitHub Actions 用 Gradle wrapper，不需要本机装 gradle：

```sh
./gradlew assembleDebug
```

36 MB 的内核二进制不进仓库。`scripts/build-kernel.sh` 会克隆上游 v2.63.23 源码、
打上 `kernel/*.patch`（本仓库对内核的唯一改动）、编前端、交叉编译出
`app/src/main/jniLibs/arm64-v8a/libfbserver.so`——CI 也走同一条路，
按补丁哈希缓存，改 Java 时不会重编内核。

## 发版（自动创建 GitHub Release）

```sh
./release.sh          # 升 patch -> 本地编译验证 -> 提交 -> 打 tag vX.Y.Z -> push
```

push tag 之后 GitHub Actions 会自动：编内核（命中缓存则跳过）→ 编 APK →
校验 tag 与 `version.properties` 一致 → 创建 Release 并挂上
`FileBrowserAndroid-<版本>-debug.apk` 和 `SHA256SUMS.txt`，说明里列出上个版本以来的提交。
Release 已存在时重跑 workflow 会覆盖附件与说明。
