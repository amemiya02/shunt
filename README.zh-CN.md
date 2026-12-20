<p align="center">
  <img src="docs/assets/icon.svg" width="112" height="112" alt="Shunt 图标">
</p>

<h1 align="center">Shunt</h1>

<p align="center">
  <b>开源的 Android 下载管理器。</b><br>
  多连接 HTTP、HLS / DASH、BitTorrent —— 一个队列，原生引擎，无广告、无账号、无追踪。
</p>

<p align="center">
  <a href="https://github.com/amemiya02/shunt/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/amemiya02/shunt?style=flat-square&color=0B4F6C"></a>
  <a href="https://github.com/amemiya02/shunt/actions/workflows/ci.yml"><img alt="CI" src="https://img.shields.io/github/actions/workflow/status/amemiya02/shunt/ci.yml?branch=main&style=flat-square&label=CI"></a>
  <a href="https://github.com/amemiya02/shunt/releases"><img alt="Downloads" src="https://img.shields.io/github/downloads/amemiya02/shunt/total?style=flat-square&color=0B4F6C"></a>
  <a href="LICENSE"><img alt="许可证" src="https://img.shields.io/github/license/amemiya02/shunt?style=flat-square"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-2.5-7F52FF?style=flat-square&logo=kotlin&logoColor=white">
  <img alt="Rust" src="https://img.shields.io/badge/Rust-engine-B7410E?style=flat-square&logo=rust&logoColor=white">
</p>

<p align="center">
  <a href="README.md">English</a> · <b>简体中文</b>
</p>

<p align="center">
  <img src="docs/screenshots/zh/transfers.png" width="24%" alt="进行中的任务">
  <img src="docs/screenshots/zh/detail.png" width="24%" alt="任务详情：实时分段与速度曲线">
  <img src="docs/screenshots/zh/probe.png" width="24%" alt="添加面板：探测链接">
  <img src="docs/screenshots/zh/completed.png" width="24%" alt="已完成的下载">
</p>

## 为什么选 Shunt

- **服务器允许多快，就跑多快。** 单文件最多 32 个连接，按剩余时间做任务窃取，不会被一个慢连接卡在最后几个百分点。
- **下载不会白费。** 暂停、断网、被系统杀掉、手机重启之后，都从中断的那个字节继续。签名链接过期时保留已下载的数据，
  拿到新链接并确认是同一个文件后接着下。
- **一个应用，三种协议。** HTTP(S) 文件；未加密的 HLS / DASH 流，在本机混流成 MP4；磁力链接与 `.torrent`，支持边下边播。
- **谨慎对待你的凭据。** Cookie 和认证头加密存储，只发给它们原本所属的源，绝不会被带到重定向目标或 CDN。
- **关键路径用原生代码。** Rust 引擎搬运 HTTP 字节，libtorrent 负责 BitTorrent，上层是 Kotlin 控制层和
  Material 3 界面（动态取色，适配平板与折叠屏）。
- **属于你。** GPL-3.0 许可，通过 GitHub Releases 发布，没有统计、没有广告、不需要账号。

## 获取

从 [Releases 页面](https://github.com/amemiya02/shunt/releases/latest) 下载最新 APK —— `arm64-v8a` 适用于几乎所有现役手机，
`universal` 通用 —— 或者用 [Obtainium](docs/OBTAINIUM.md) 跟踪发布并自动更新。需要 Android 8.0 或更高版本。
应用语言默认跟随系统（英文与简体中文）；在 Android 13 及以上，也可以在系统设置里单独为 Shunt 选择语言。

## 功能

**HTTP(S) 下载**
- 多连接分段下载，动态任务窃取：某个连接做完自己的部分后，会接手预计最后完成的那一段的尾部，避免一个慢连接拖住整个下载。
- 中断（暂停、断网、应用被杀、手机重启）后从中断处继续。每个引擎为每个任务保存自己的续传状态，未完成的文件以
  `<文件名>.shunt.part` 写入，完成后才改名。
- 链接过期：传输途中服务器返回 401、403 或 410 时，任务进入**需要刷新**状态，已下载的数据全部保留。提供新链接（或让嗅探器重新打开原网页抓取），
  Shunt 会先确认它指向同一个文件（大小、ETag / Last-Modified，或重新抓取已下载部分的样本比对），再继续下载。
- 探测不会消耗一次性链接：Shunt 只读取 `Range: bytes=0-` 的 `GET` 请求的响应头。
- 可按任务设置连接数，全局下载/上传限速，自定义 User-Agent，HTTP 或 SOCKS5 代理。
- 可选校验：填写 `sha256:` 或 `md5:` 值，完成后校验；Shunt 也会记录已完成文件的 SHA-256。

**流媒体**
- 无 DRM 的 HLS 与 DASH：选择清晰度，下载分片，在设备上重新封装为普通 MP4。

**BitTorrent**
- 磁力链接与 `.torrent` 文件，可选择种子内的文件，DHT，peer 列表，可选做种。
- 边下边播：顺序下载并优先首尾分块，并在 `127.0.0.1` 上提供支持 Range 的本地 HTTP 流，任何视频播放器都能在下载过程中打开。

**把链接交给 Shunt 的方式**
- 任意应用的分享菜单和“选中文字”菜单。
- 外部下载器：支持“用其他应用打开”下载的浏览器和应用，会把 URL 连同 Cookie、Referer、User-Agent（如有）一起交给 Shunt。
- 快捷设置磁贴和桌面快捷方式，读取剪贴板中的链接。
- [Shunt Bridge](docs/BRIDGE.md) 浏览器扩展（优先支持 Firefox for Android），在浏览器中拦截下载并连同网站 Cookie 一起交给 Shunt。
- 内置嗅探器：一个浏览器页面，列出网页发出的媒体和文件请求。

所有入口都会进入同一个添加面板：先探测链接，显示文件名、大小、能否续传、流媒体清晰度或种子文件树，再由你确认开始。

**后台运行**
- Android 14 及以上，传输以*用户发起的数据传输*（user-initiated data transfer）作业运行并显示进度通知；Android 8–13
  （以及 Android 14+ 拒绝该作业时）改用 `dataSync` 前台服务。
- 队列与并发上限、仅 Wi-Fi 任务、网络变为按流量计费时自动暂停、断网时等待网络而不是直接失败。

**其他**
- 分类文件夹（Video、Audio、Archives、Apps、Docs、Images、Torrents、Other）。
- 浅色、深色和 AMOLED 纯黑主题，Android 12+ 支持动态取色。
- 英文与简体中文界面。
- 检查仓库 GitHub Releases 上的更新；仅当新版本的签名证书与已安装版本一致时才会安装。

## 限制

- **不支持 DRM。** 受 Widevine、PlayReady、FairPlay 保护的流无法下载，以后也不会支持。仅做 AES-128 分片加密的 HLS
  不属于 DRM，可以下载；SAMPLE-AES 及其他密钥系统会被拒绝。
- **只支持点播流。** HLS 媒体播放列表必须是 VOD，DASH 清单必须是静态的；不录制直播。
- **有意采用 HTTP/1.1 多连接。** 分段下载会建立多条独立的 HTTP/1.1 连接。HTTP/2 和 HTTP/3 会把所有请求复用到一条连接上，
  分段就失去了意义，因此引擎传输时不使用它们。
- **嗅探器基于 WebView。** 它能看到网页发出的请求，但看不到在内存中拼装的媒体（`blob:` 地址和 Media Source Extensions
  播放器），也看不到 DRM 流。网页在其中的表现也可能与完整浏览器不同。
- **暂无局域网 / 远程控制模式。**
- **重新封装使用 Android 的 `MediaExtractor` + `MediaMuxer`，而不是 FFmpeg。** 只做流复制不转码，保留一条视频轨和一条音频轨，
  输出 MP4。MediaMuxer 无法放入 MP4 的编码会导致后处理失败。
- **BT 的原生代码来自 Maven。** libtorrent4j 的 Android 预编译库从 Maven Central 获取；其余部分（包括 Rust 引擎）均从源码构建。

## 架构

模块关系图见英文 README 的 [Architecture](README.md#architecture) 一节。界面只与一个接口 `ShuntController` 交互；
控制器负责队列、Room 中的任务记录和所有策略决定，引擎负责磁盘上的数据和自己的续传状态。
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)（英文）说明了各项约定及其设计理由。

## 从源码构建

| 工具 | 版本 |
|---|---|
| JDK | 21 |
| Android SDK | platform `android-37.2`，build-tools `36.0.0` |
| Android NDK | `29.0.14206865` |
| Rust | stable，安装 `aarch64-linux-android`、`armv7-linux-androideabi`、`x86_64-linux-android` 目标 |
| cargo-ndk | `4.1.2` |
| Node.js（仅扩展） | 22 或更高 |

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --version 4.1.2 --locked
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/29.0.14206865"

# 1. 原生 HTTP 引擎：先在本机跑测试，再生成 engine/http/src/main/jniLibs/<abi>/libshunt_http.so
(cd engine/http/rust && cargo test --locked)
engine/http/build-native.sh

# 2. 应用
./gradlew testDebugUnitTest assembleDebug        # 输出在 app/build/outputs/apk/debug/

# 3. 浏览器扩展
(cd bridge-extension && npm test && npm run lint)
```

UniFFI 生成的 Kotlin 绑定已提交到仓库，构建时不需要 `uniffi-bindgen`。Gradle 需要 JDK 21：如果默认的 `java` 不是这个版本，
请在 `~/.gradle/gradle.properties` 中设置 `org.gradle.java.home`。正式版构建从环境变量读取签名密钥，见
[CONTRIBUTING.md](CONTRIBUTING.md#releases)。

## 深度链接协议

任何应用、脚本或扩展都可以打开下列 URI，把下载交给 Shunt。Shunt 会弹出添加面板，用户确认之前不会开始下载。

**打包形式**（Shunt Bridge 使用）：

```
shunt://add?d=<base64url(UTF-8 JSON)，不带填充>
```

```json
{
  "url": "https://cdn.example.com/files/app-release.apk",
  "headers": { "Cookie": "session=…", "Referer": "https://example.com/downloads", "User-Agent": "Mozilla/5.0 …" },
  "page": "https://example.com/downloads",
  "filename": "app-release.apk"
}
```

| 字段 | 必填 | 含义 |
|---|---|---|
| `url` | 是 | `http://`、`https://` 或 `magnet:` URI，其他协议会被忽略。 |
| `headers` | 否 | 字符串值组成的对象，下载的每个请求都会带上。名称不区分大小写，常用的有 `Cookie`、`Referer`、`User-Agent`、`Authorization`。 |
| `page` | 否 | 链接所在的网页，用于刷新过期链接；缺省时取 `headers.Referer`。 |
| `filename` | 否 | 建议的文件名。 |

没有的字段直接省略，不要传 `null`。整个 URI 应尽量短（Shunt Bridge 的上限是 32 KiB，超长时先去掉 Cookie）。

**普通形式**，方便在脚本中使用：

```
shunt://add?url=<编码>&referer=<编码>&cookie=<编码>&ua=<编码>&filename=<编码>&page=<编码>
```

所有值都需百分号编码，只有 `url` 必填。用 `adb` 的例子：

```sh
adb shell am start -a android.intent.action.VIEW \
  -d "'shunt://add?url=https%3A%2F%2Fexample.com%2Ffile.zip&filename=file.zip'"
```

## 存储

Shunt 根据你授予的权限决定下载位置：

- **授予“所有文件访问权限”时**（Android 11+ 为 `MANAGE_EXTERNAL_STORAGE`，Android 8–10 为存储权限），引擎直接写入
  `Download/Shunt` 或你选择的其他文件夹；除非关闭分类，否则按类别建子文件夹。
- **未授予时**，引擎写入 Shunt 的应用专属目录（`Android/data/app.shunt/files/downloads`）。在 Android 10 及以上，
  文件完成后通过 MediaStore 发布到 `Download/Shunt/…`，随后删除私有副本；在 Android 8–9 上文件留在应用专属目录中。

速度方面：Android 11 起，共享存储经由 FUSE 文件系统提供，“所有文件访问权限”只是允许使用普通文件路径，每次读写仍然经过
FUSE。应用专属目录是例外：Android 对应用自己的 `Android/data` 目录绕过 FUSE，因此在那里写入能达到原生文件系统速度
（部分 Android 12+ 设备启用了 FUSE passthrough，差距会缩小）。私有模式的代价是发布时多一次复制。留在应用专属目录中的文件
其他应用看不到，卸载 Shunt 时会被删除。

## 在激进的厂商 ROM 上保持后台下载

Shunt 通过上面的用户发起作业和前台服务遵守 Android 自身的规则，但不少厂商（小米 HyperOS/MIUI、OPPO ColorOS / realme UI /
一加 OxygenOS、vivo OriginOS/Funtouch、华为 EMUI/HarmonyOS，三星 One UI 程度较轻）另有自己的进程查杀机制。如果熄屏后长时间下载会中断：

1. 将 Shunt 的电池使用设为**无限制** / **不限制**（设置 → 应用 → Shunt → 电池）。
2. 在 ROM 提供的地方允许**自启动** / **自动启动** / **后台运行**。
3. 对会清理未锁定应用的 ROM，在最近任务界面中锁定 Shunt（长按卡片 → 锁定）。
4. 三星设备上，不要把 Shunt 放进“休眠应用”和“深度休眠应用”。

各厂商的详细步骤见 [dontkillmyapp.com](https://dontkillmyapp.com/)。引擎在传输过程中不断保存续传检查点，并在 Android
通知即将停止传输时立即落盘，因此被杀掉的任务下次运行时会从最后一个持久化的检查点继续。

## 参与贡献

见 [CONTRIBUTING.md](CONTRIBUTING.md)（英文）。

## 许可证

Shunt 是自由软件：你可以依据自由软件基金会发布的 GNU 通用公共许可证第 3 版，或（由你选择）任何更新的版本，重新分发和/或修改它。
见 [LICENSE](LICENSE)。
