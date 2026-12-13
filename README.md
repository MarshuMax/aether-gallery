<!-- markdownlint-disable MD041 MD028 MD033 -->
<p align="center">
  <img src="docs/assets/logo.png" width="112" alt="Aether">
</p>

<h1 align="center">Aether</h1>

<p align="center">
  给小米 / HyperOS 用的独立相册客户端：原图原样存云端，本地只留缩略图或直接释放原件，不触发双向联动删云端。
</p>

<p align="center">
  <a href="README.md">中文</a> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-10--16%20(API%2029--35)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 10-16">
  <img src="https://img.shields.io/badge/Rust%20Core-16%20KB%20Aligned-DEA584?style=flat-square&logo=rust&logoColor=black" alt="Rust 16 KB Aligned">
  <a href="https://github.com/MarshuMax/aether-gallery/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/MarshuMax/aether-gallery/ci.yml?branch=main&style=flat-square&label=CI" alt="CI"></a>
  <a href="https://github.com/MarshuMax/aether-gallery/releases"><img src="https://img.shields.io/github/v/release/MarshuMax/aether-gallery?style=flat-square&color=2563EB" alt="Release"></a>
</p>

> [!IMPORTANT]
> Aether 是非官方第三方开源客户端，与小米科技有限责任公司（Xiaomi）无任何关联或背书关系。项目仅用于个人学习与设备空间管理，涉及任何文件清理操作前，请先对重要原件留好独立备份。

> [!IMPORTANT]
> 自 2.4.2 起，**「设置 → 保护云端原件」默认开启**。在此状态下，应用会从界面到底层接口同时阻止一切云端删除、彻底删除、双向删除以及可能引发 HyperOS 同步联动的系统回收站操作，只允许释放经过逐字节校验的本地原件。临时解锁仅在当前进程生效，重启应用、换号或切换引擎后自动重新上锁。

## 为什么做这个项目

用小米手机开着小米云相册，时间久了机身存储迟早见底。真正想动手清空间时，很容易碰到几个让人头疼的问题：

- **双向联动删原片**：系统相册里把手机上的原图删掉，云端那份也会跟着进回收站；想单向腾出手机空间，反而提心吊胆。
- **缩略图和原图混在一起**：系统优化存储后，本地留着一大堆几十 KB 的压缩缩略图和转码后的 720p 视频，不看详情很难分清哪些已经安全在云端、哪些还是没上传的本地原片。
- **怕缩略图把原片顶包**：如果工具没认出小米自带的缩略图（包括无 `ext` 的 EXIF `{"sha1":"..."}` 或 MP4 里的 `com.xiaomi.micloud.sha1`），轻则把缩略图标成「仅本地」误导你，重则把压缩版又传回云端。

Aether 做的事情很单纯：**把原图和原视频原原本本传到云端，本地只留缩略图或直接释放本地原件；云端原件不动，需要时再随时把完整原图拉回手机。**

## 界面预览

<p align="center">
  <img src="docs/assets/screenshot-timeline.png" width="23%" alt="时间轴与四态筛选">
  <img src="docs/assets/screenshot-release.png" width="23%" alt="安全释放手机空间">
  <img src="docs/assets/screenshot-albums.png" width="23%" alt="相册与云端覆盖率">
  <img src="docs/assets/screenshot-settings.png" width="23%" alt="双引擎与原件保护设置">
</p>

## 最小可用步骤

1. **安装 APK**
   - 从 [Releases](https://github.com/MarshuMax/aether-gallery/releases) 获取对应架构的安装包：现代小米手机选 `arm64-v8a`，不确定机型选 `universal`；想和原版并存测试选 `preview`（包名 `com.midrive.gallery.preview`，桌面名「Aether 预览版」）。
   - 如果仓库未配置发布签名密钥，Release 提供的是已做 16 KB 对齐的 `-unsigned.apk`，下载后用自己的密钥通过 `apksigner` 签名即可安装。
2. **授予必要权限**
   - 打开 Aether，按提示授予「照片和视频」以及「访问媒体位置」权限（Android 10+ 缺少媒体位置权限时系统会抹掉 EXIF 中的 GPS 字段，Aether 会拒绝上传残缺副本）。
   - 如果要在云相册模式下直接释放本地原件，还需要在系统设置里授予「所有文件访问权限」，并在应用「设置」里打开「允许直接释放本地原件」。
3. **登录小米账号**
   - 在应用内通过网页、扫码或短信登录小米账号。默认使用**小米云相册模式**（直连 `i.mi.com/gallery/`，直接复用系统云相册索引和缩略图）；如果不想和系统相册沾边，可以在「设置」里切到**小米云盘模式**（独立备份到网盘 `/PhotoVault/` 目录）。
4. **等待首轮扫描与云端全量索引完成**
   - 首次登录时，本地 MediaStore 扫描和云端全量索引回填会在后台分批进行。索引未拉完前，Aether 会主动禁止上传和系统回收站删除，避免误判或重复上传。
5. **开始释放空间或增量备份**
   - **释放本地原件**：切到顶部 **「可释放」** 标签（双端 SHA-1 与字节数完全一致的原件），勾选后点释放并做当次确认。Aether 会在 Wi-Fi 下先把云端原件完整回读校验一遍，确认字节和 SHA-1 无误后再直接清理本地原件（不进系统回收站）。
   - **上传本地新片**：切到 **「仅本地」** 标签（已识别的小米压缩缩略图和缩略视频不会出现在这里），点上传或开启按相册自动备份。上传完成后同样会从云端回读验真，确认云端拿到的是完整原片才标记为双端同步。
   - **按需取回原图**：在 **「仅云端」** 里浏览轻量缩略图，点「下载原图」即可把原件拉回相册；新文件会校验 SHA-1 后以独立文件写入，不会覆盖本地原有文件。

## 功能概览

| 能力 | 说明 |
| --- | --- |
| 原图上云 / 缩略图识别 | 识别小米云相册 JPG/PNG/WebP/HEIC 缩略图（含 `{"ext","sha1"}` 与无 `ext` 的 `{"sha1"}`）以及转码 MP4 视频（`com.xiaomi.micloud.sha1` / `MiCloudSHA1`），不会把缩略图塞进「仅本地」，也不会误传回云端 |
| 四态视图筛选 | 顶部胶囊一键切换 `全部` / `可释放（双端均有）` / `仅本地` / `仅云端`，卡片左下角带存储状态角标 |
| 双云端引擎切换 | **小米云相册模式**（直连 `i.mi.com/gallery/`，与原版互通）与 **小米云盘模式**（独立存入 `/PhotoVault/`，彻底解耦系统同步）随时切换 |
| 零信任回读校验 | 普通上传、KSS 秒传和直接释放本地原件前，都会从云端下载地址完整回读字节并核对大小与 SHA-1（流式计算，不落盘副本） |
| 原件保护总闸 | 默认开启「保护云端原件」（仅内存生效，重启/换号/切引擎自动恢复），阻止云端删图、彻底删除、双向删除及会引发联动的系统回收站操作 |
| 同名防顶包拦截 | 双引擎上传前校验目标目录同名不同内容冲突，并锁定待上传文件的大小与 SHA-1，防止修改或缩略图顶替云端原件 |
| HyperOS 风格时间轴 | 右侧快速时间轴胶囊滑块 + 年/月刻度 + 按需 EXIF/视频 GPS 逆地理编码日期标题 + 动态照片与流式云视频播放 |
| Rust 原生核心 | `libaether_core.so` 承担 `ring` 硬件加速 SHA-1、EXIF/ISOBMFF 头部 O(1) `pread64` 解析、TLS 1.3 直连与 POSIX 原子释放，全架构 16 KB ELF 对齐 |

## 工作方式

```text
手机本地 MediaStore（仅公共图片/视频，绝不碰 secretAlbum）
   │
   ├─► Rust 原生核心（libaether_core.so, 16 KB 对齐）
   │     ├─ 头部解析：EXIF 0x9286 UserComment / MP4 com.xiaomi.micloud.sha1
   │     ├─ 硬件加速流式 SHA-1（ring + pread64，不改动文件偏移）
   │     └─ TLS 1.3 直连 / KSS 分片上传 / POSIX 零回收站原子释放
   │
   ├─► Room v5 本地索引与对账引擎（UnifiedReconciler）
   │     ├─ 强一致（SHA-1 + Size）       ─► 双端都有（可释放）
   │     ├─ 缩略图标记（isSlimThumbnail） ─► 关联云端原件（仅云端），绝不进「仅本地」
   │     └─ 头部暂不可读（slimCheckPending）─► 暂缓展示与上传，下次扫描重检
   │
   └─► 双云端存储引擎（i.mi.com）
         ├─ 小米云相册（/gallery/）：共享官方索引与缩略图
         └─ 小米云盘（/drive/v2）：独立备份至 /PhotoVault/
```

## 安全边界与已知取舍

- **Wi-Fi 流量开销**：因为上传后和直接释放前都会从云端完整回读校验原件，额外下载流量约等于本次校验的原件总大小，建议在 Wi-Fi 下执行批量上传和释放。日常浏览云图只拉轻量缩略图，不会触发回读。
- **不覆盖本地旧文件**：点击「下载原图」时，新文件会在写入并回读 SHA-1 通过后才对系统相册可见，旧文件原样保留（重名时系统会自动加序号），避免误覆盖你编辑过的副本。
- **后台绝不静默续删**：旧版中断或失败的云端删除不会在后台队列里自动重试；合并项若对应多份云端副本也会阻止直接删除。
- **隐私隔离**：只扫描 Android 公共 `MediaStore.Images` 与 `MediaStore.Video`，不会触碰系统相册的 `MIUI/Gallery/cloud/secretAlbum` 私密相册目录及 `.sa`/`.sav`/`.lsa` 加密文件。
- **系统相册回显**：直接释放本地原件后，系统小米相册是否自动回显云端缩略图及按需恢复，取决于机型、HyperOS 版本和系统同步开关状态，建议先用 1–2 张独立备份过的测试素材验证。

## 模块结构

| 模块 | 说明 |
| --- | --- |
| `:app` | Android 客户端（Kotlin + Jetpack Compose + Material 3 + Room v5 + Coil + Media3 ExoPlayer + WorkManager），46 项单元测试 |
| `:core:micloud` | 纯 JVM Kotlin 模块，封装 `CloudStorageProvider` 抽象、小米账号登录/无感续期（`passToken`）及云相册/云盘双协议，56 项单元测试 |
| `rust-core` | Rust 原生库（`libaether_core.so`），提供 SHA-1、EXIF/MP4 解析、直连同步与原生释放，33 项单元测试 |

## 本地构建与测试

需要 **JDK 21**、**Android SDK 35（Build Tools 35.0.0）**；重新编译原生库时另需 **Android NDK** 和 **Rust**。

```bash
# 1. 运行全部单元测试（Rust 33 + :core:micloud 56 + :app 46 = 135）
cargo test --manifest-path rust-core/Cargo.toml
./gradlew :core:micloud:test :app:testDebugUnitTest

# 2. 构建 Release APK（仓库已内置 16 KB 对齐的 arm64-v8a / armeabi-v7a .so）
./gradlew :app:assembleRelease                     # 正式版（com.midrive.gallery）
./gradlew -PaetherPreview=true :app:assembleRelease # 并存预览版（com.midrive.gallery.preview）
./gradlew -PaetherAbiSplits=true :app:assembleRelease # 按架构拆包 + 通用包
```

默认 Release 不使用 debug 密钥，请用 Build Tools 35+ 手动对齐和签名：

```bash
zipalign -P 16 4 app/build/outputs/apk/release/app-release-unsigned.apk aligned.apk
apksigner sign --ks "$AETHER_KEYSTORE" --ks-key-alias "$AETHER_ALIAS" --out Aether.apk aligned.apk
apksigner verify --verbose --print-certs Aether.apk
zipalign -c -P 16 4 Aether.apk
```

重新编译 Rust 原生库（可选，参考 [`rust-core/.cargo/config.toml.example`](rust-core/.cargo/config.toml.example)）：

```bash
cd rust-core
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi
cp target/aarch64-linux-android/release/libaether_core.so ../app/src/main/jniLibs/arm64-v8a/
cp target/armv7-linux-androideabi/release/libaether_core.so ../app/src/main/jniLibs/armeabi-v7a/
```

## GitHub Actions CI 与自动多平台 Release

- **持续测试（[`.github/workflows/ci.yml`](.github/workflows/ci.yml)）**：每次推送 `main` / `fix/**` / `feat/**` 或提交 PR 时自动跑通全部 Rust 与 Kotlin 单测、验证仓库内 `.so` 的 16 KB ELF 对齐，并试构建正式版与预览版 Release APK 及 `zipalign -c -P 16 4` 校验。
- **自动多平台 Release（[`.github/workflows/release.yml`](.github/workflows/release.yml)）**：推送 `v*` 标签（如 `git tag v2.4.2 && git push origin v2.4.2`）或在 Actions 页面手动触发时，先跑通全量测试，再矩阵编译 `arm64-v8a`、`armeabi-v7a`、`x86_64` 三个架构的 16 KB 对齐 `libaether_core.so`，并自动发布分架构 APK、通用 APK、预览版 APK 与 `SHA256SUMS.txt`。

如需自动签名发布的 APK，在仓库 `Settings → Secrets and variables → Actions` 配置以下 Secrets（未配置时自动产出 16 KB 对齐的 `-unsigned.apk`）：

| Secret | 用途 |
| --- | --- |
| `AETHER_KEYSTORE_BASE64` | 发布密钥库文件的 Base64 编码 |
| `AETHER_KEYSTORE_PASSWORD` | Keystore 密码 |
| `AETHER_KEY_ALIAS` | Key 别名 |
| `AETHER_KEY_PASSWORD` | Key 密码（留空则复用 Keystore 密码） |
| `AETHER_PREVIEW_*`（可选） | 如需预览版使用独立签名密钥，可按同名加 `PREVIEW_` 配置 |
