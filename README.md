# Aether Gallery (`com.midrive.gallery`)

> 面向小米 / HyperOS 设备的独立 Android 相册（Kotlin + Jetpack Compose + Rust JNI 核心），解决原版相册“双向联动删除”痛点，提供**单向安全释放本地原图（按需取回云端原件）**、**三态视图筛选**、**双云端引擎切换**与 **HyperOS 4 风格时间轴滑块定位**。

## 2.4.2 使用前须知

- 预览包使用 `com.midrive.gallery.preview`，版本号 14。使用同一预览证书签名后可以升级 2.4.1 预览版。与原版 2.4.0 并存时会共用系统媒体库和同一账号的云数据，避免同时开启两套自动备份。
- 默认开启「设置 → 保护云端原件」。Aether 阻止移入云端回收站、彻底删除、双向删除和可能引起系统联动的手机回收站操作。关闭保护只在当前进程有效，换账号或切换云端引擎后也会恢复。旧版未完成的云端删除任务作废，刷新和重新登录均不会续删。
- 要释放本地原件，请只选择「可释放」项目。需要 Android 11 或以上、所有文件访问权限、「允许直接释放本地原件」开关及当次确认。直接释放不会进入手机回收站。其他客户端和 HyperOS 的同步操作不受 Aether 控制。
- 普通上传、秒传及直接释放前都会从云端完整回读文件，逐块核对大小和 SHA-1。每次核对额外消耗约一份原件大小的下载流量，建议连接 Wi-Fi。回读不创建相册文件。若网络中断或内容不符，保留本地原件，不自动删除云端对象。出现冲突时请刷新索引并核对，同名文件可更名后再传。
- 从旧版升级后会重新检查本地媒体。已识别的小米缩略图不会出现在「仅本地」或被上传。无法读取标记的文件会暂缓展示和备份，下次扫描重新检查。没有任何标记的压缩副本需要结合云端索引判断，无法仅凭文件大小准确识别。
- 点击「下载原图」后，新文件在写入、回读通过后才对系统相册可见。保留旧文件，重名时系统可能加上序号。系统小米相册的缩略图回显取决于设备和同步状态。
- 临时解锁后，包含多份云端副本的合并项仍会阻止删除。仅删云端时，保留副本可能位于公共目录 `Pictures/云翼本地保留/` 或 `Movies/云翼本地保留/`。请检查其他同步工具是否会重新上传。

## 核心特性

- **双云端存储引擎无缝切换**
  - **小米云相册引擎（默认）**：直连 `i.mi.com/gallery/` 官方云相册，复用原相册云端索引与缩略图体系，上传与下载原图均与官方相册互通。
  - **小米云盘引擎（独立网盘）**：直连 `i.mi.com/drive/v2` 备份至 `/PhotoVault/`，与系统相册双向同步完全解耦，支持客户端 WebP 缩略图缓存。
- **安全三选一删除与「原地瘦身」释放空间**
  - **仅删本地原图 · 保留云端** 直接释放前逐项核对云端内容及本地实际文件。云端原件不可验证或本地发生修改时保留原片。
  - **仅删云端 · 保留本地**：先写入本地防重传黑名单（`upload_exclusion_list`），再软删至云端回收站。
  - **本地与云端一起删除** 需临时关闭保护并二次确认，失败或中断后请刷新核对，后台不会自动重试。
- **四态快速筛选**：`全部` / `可释放（双端均有）` / `仅本地` / `仅云端`，并在卡片与相册页展示直观的存储统计柱状图、同步进度条与通知栏实时进度。
- **HyperOS 4 时间轴快速定位**：右侧动态方向胶囊滑块 + 悬浮毛玻璃「时间 · 拍摄地点/相册 · 列表进度」气泡 + 年/月比例标尺 + 按需 EXIF/视频 GPS 逆地理编码日期标题（`5月26日 | 北京市, 顺义区`）。
- **Rust 原生核心 (`rust-core`)**：基于 JNI 的流式 SHA-1/MD5/分段校验、KSS 分片元数据计算与防误删对账核验，双架构（`arm64-v8a` / `armeabi-v7a`）已按 Android 15+ 要求完成 16 KB (`0x4000`) ELF 对齐。
- **隐私安全边界**：仅扫描 Android 公共 `MediaStore.Images` / `MediaStore.Video`，天然隔离、绝不触碰原版小米相册的 `MIUI/Gallery/cloud/secretAlbum` 私密相册目录及 `.sa`/`.sav`/`.lsa` 加密文件。

## 模块结构

| 模块 | 说明 |
| --- | --- |
| `:app` | Android 客户端（Jetpack Compose + Material 3 + Room v5 + Coil + Media3 ExoPlayer + WorkManager），含 46 项单元测试 |
| `:core:micloud` | 纯 JVM Kotlin 模块，封装 `CloudStorageProvider` 抽象、小米账号登录/无感续期（`passToken`）及云相册/云盘双协议客户端，含 56 项单元测试 |
| `rust-core` | Rust 原生静态/动态库（`libaether_core.so`），含 33 项核心逻辑单元测试 |

## 本地构建与测试

### 运行单元测试

```bash
# Kotlin 单元测试（:core:micloud 56 + :app 46）
./gradlew :core:micloud:test :app:testDebugUnitTest

# Rust 核心单元测试（33）
cargo test --manifest-path rust-core/Cargo.toml
```

### 构建 Release APK

仓库已内置最新编译好的 16 KB 对齐 `app/src/main/jniLibs/*/libaether_core.so`，配置好 Android SDK（`local.properties`）后可直接构建：

```bash
# 并存预览版
./gradlew -PaetherPreview=true :app:assembleRelease

# 原包名版本
./gradlew :app:assembleRelease
```

两条命令共用输出位置 `app/build/outputs/apk/release/app-release-unsigned.apk`，请将所需的产物单独保存。Release 默认不再使用 debug 密钥。用 Android Build Tools 35 或更高版本对目标产物进行对齐、签名和验证。示例中的 AETHER_KEYSTORE 和 AETHER_ALIAS 分别指向你自己的密钥库文件和密钥别名。

```bash
zipalign -P 16 4 app/build/outputs/apk/release/app-release-unsigned.apk aligned.apk
apksigner sign --ks "$AETHER_KEYSTORE" --ks-key-alias "$AETHER_ALIAS" --out Aether.apk aligned.apk
apksigner verify --verbose --print-certs Aether.apk
zipalign -c -P 16 4 Aether.apk
```

覆盖旧版还需要包名和签名匹配。原版 2.4.0 的签名证书 SHA-256 为 `fbab8b6b17611a972300f1f11fb1cca3244e4708ea05ac30bf0ec08e6c84d603`。预览版的本地测试密钥未加入仓库。请保管好自己的发布密钥。

### 小米手机验收

1. 先在独立位置备份一张普通照片、一张动态照片和一段视频，记录各原件 SHA-256。
2. 只上传测试副本，核对同一账号的云相册中能否下载完整原件。关闭直接释放或撤销授权时，本地原片应保留。
3. 在 Wi-Fi 下用单张测试副本确认释放。断网、临时取消和校验失败时，尚未提交的原件应保留。
4. 在系统相册中等待同步，重启后确认同一条目仍在。使用系统相册的下载原图功能，核对字节指纹、拍摄时间和动态照片内容，再单独验证 Aether 下载。
5. 使用两个测试账号确认退出、换号、引擎切换后不会显示旧缓存或继续执行旧任务。
6. 授予照片和视频读取权限后等待本地扫描与云端索引完成。检查「仅本地」中没有带小米 UserComment 或视频标记的缩略图，普通小图片仍保留。核对已下载原图与同名旧预览分别保存在独立文件中。
7. 在默认保护下，检查云端删除、双向删除、彻底删除均不可执行。用独立测试副本检查同名不同内容的上传被拒绝，原有云端文件保持完整。

### 重新编译 Rust JNI 库（可选）

参考 [`rust-core/.cargo/config.toml.example`](rust-core/.cargo/config.toml.example) 配置本地 Android NDK 路径后执行：

```bash
cd rust-core
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi
cp target/aarch64-linux-android/release/libaether_core.so ../app/src/main/jniLibs/arm64-v8a/
cp target/armv7-linux-androideabi/release/libaether_core.so ../app/src/main/jniLibs/armeabi-v7a/
```

## GitHub Actions CI 与自动多平台 Release

- **持续测试（`.github/workflows/ci.yml`）**：每次推送到 `main` / `fix/**` / `feat/**` 或提交 PR 时自动运行：
  - `rust-test`：运行全部 Rust 单元测试并核验仓库内 `libaether_core.so` 的 16 KB (`0x4000`) ELF 对齐。
  - `android-unit-test`：运行 `:core:micloud:test` 与 `:app:testDebugUnitTest` 全部单元测试。
  - `android-build-verify`：验证正式版与并存预览版 Release 构建及 `zipalign -c -P 16 4` 对齐检查。
- **自动多架构 Release（`.github/workflows/release.yml`）**：推送 `v*` 标签（如 `git tag v2.4.2 && git push origin v2.4.2`）或在 GitHub Actions 页面手动触发 `workflow_dispatch` 时自动执行：
  - 先跑通全量 Rust + Kotlin 单元测试，再通过矩阵并行交叉编译 16 KB 对齐的 `arm64-v8a`、`armeabi-v7a`、`x86_64` 三架构 `libaether_core.so`。
  - 通过 `-PaetherAbiSplits=true` 自动打包并发布分架构 APK（`arm64-v8a`、`armeabi-v7a`、`x86_64`、`universal`）+ 并存预览版 APK（`preview-arm64-v8a`、`preview-universal`）与 `SHA256SUMS.txt`。
  - 在仓库 `Settings → Secrets and variables → Actions` 配置 `AETHER_KEYSTORE_BASE64`、`AETHER_KEYSTORE_PASSWORD`、`AETHER_KEY_ALIAS`、`AETHER_KEY_PASSWORD`（可选另配 `AETHER_PREVIEW_*`）后会自动使用 `apksigner` 签名并校验；未配置密钥时会自动产出 16 KB 对齐的 `-unsigned.apk`，绝不静默使用 debug 密钥。
