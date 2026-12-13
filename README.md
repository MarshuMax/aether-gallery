# Aether Gallery (`com.midrive.gallery`)

> 面向小米 / HyperOS 设备的独立 Android 相册（Kotlin + Jetpack Compose + Rust JNI 核心），解决原版相册“双向联动删除”痛点，提供**单向安全释放本地原图（按需取回云端原件）**、**三态视图筛选**、**双云端引擎切换**与 **HyperOS 4 风格时间轴滑块定位**。

## 2.4.1 使用前须知

- 预览包名为 `com.midrive.gallery.preview`，桌面名称为「Aether 预览版」。它与 2.4.0 使用不同的应用数据目录，但媒体库和同一小米账号中的照片仍然共用。请用独立备份过的测试素材验证，避免同时开启两个版本的自动备份。
- 云相册直接释放需要 Android 11 或更高版本、所有文件访问权限、设置里的「允许直接释放本地原件」以及当次确认。文件不会进入手机回收站。关掉开关后，云相册保留本地原件，云盘模式可改走系统回收站。Android 10 下停用涉及本地文件的删除。
- 云相册详情未提供实时指纹时，客户端会从下载地址完整读取并核对字节数和 SHA-1，按块计算，不向相册写入副本。流量约等于待核验的原件总大小，建议使用 Wi-Fi。仅浏览云端图片不会触发这项释放前校验。
- 缩略图和原件之间的原地替换只走同目录原子替换。无法安全瘦身时会跳过。系统小米相册能否自动回显及按需恢复，需要在目标机型上验证。
- 退出账号会清理云图预览缓存、重置备份选择和直接释放开关。切换云端引擎会关闭自动备份。无法确认归属的旧待删除任务不会自动重放。
- 仅删云端时，保留的本地图片或视频可能位于公共目录 `Pictures/云翼本地保留/` 或 `Movies/云翼本地保留/`。请检查其他同步工具是否会重新上传。

## 核心特性

- **双云端存储引擎无缝切换**
  - **小米云相册引擎（默认）**：直连 `i.mi.com/gallery/` 官方云相册，复用原相册云端索引与缩略图体系，上传与下载原图均与官方相册互通。
  - **小米云盘引擎（独立网盘）**：直连 `i.mi.com/drive/v2` 备份至 `/PhotoVault/`，与系统相册双向同步完全解耦，支持客户端 WebP 缩略图缓存。
- **安全三选一删除与「原地瘦身」释放空间**
  - **仅删本地原图 · 保留云端** 直接释放前逐项核对云端内容及本地实际文件。云端原件不可验证或本地发生修改时保留原片。
  - **仅删云端 · 保留本地**：先写入本地防重传黑名单（`upload_exclusion_list`），再软删至云端回收站。
  - **本地与云端一起删除**：二次确认 + Outbox 持久化队列，断网自动重试。
- **四态快速筛选**：`全部` / `可释放（双端均有）` / `仅本地` / `仅云端`，并在卡片与相册页展示直观的存储统计柱状图、同步进度条与通知栏实时进度。
- **HyperOS 4 时间轴快速定位**：右侧动态方向胶囊滑块 + 悬浮毛玻璃「时间 · 拍摄地点/相册 · 列表进度」气泡 + 年/月比例标尺 + 按需 EXIF/视频 GPS 逆地理编码日期标题（`5月26日 | 北京市, 顺义区`）。
- **Rust 原生核心 (`rust-core`)**：基于 JNI 的流式 SHA-1/MD5/分段校验、KSS 分片元数据计算与防误删对账核验，双架构（`arm64-v8a` / `armeabi-v7a`）已按 Android 15+ 要求完成 16 KB (`0x4000`) ELF 对齐。
- **隐私安全边界**：仅扫描 Android 公共 `MediaStore.Images` / `MediaStore.Video`，天然隔离、绝不触碰原版小米相册的 `MIUI/Gallery/cloud/secretAlbum` 私密相册目录及 `.sa`/`.sav`/`.lsa` 加密文件。

## 模块结构

| 模块 | 说明 |
| --- | --- |
| `:app` | Android 客户端（Jetpack Compose + Material 3 + Room v4 + Coil + Media3 ExoPlayer + WorkManager），含 33 项单元测试 |
| `:core:micloud` | 纯 JVM Kotlin 模块，封装 `CloudStorageProvider` 抽象、小米账号登录/无感续期（`passToken`）及云相册/云盘双协议客户端，含 48 项单元测试 |
| `rust-core` | Rust 原生静态/动态库（`libaether_core.so`），含 26 项核心逻辑单元测试 |

## 本地构建与测试

### 运行单元测试

```bash
# Kotlin 单元测试（:core:micloud 48 + :app 33）
./gradlew :core:micloud:test :app:testDebugUnitTest

# Rust 核心单元测试（26）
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

### 重新编译 Rust JNI 库（可选）

参考 [`rust-core/.cargo/config.toml.example`](rust-core/.cargo/config.toml.example) 配置本地 Android NDK 路径后执行：

```bash
cd rust-core
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi
cp target/aarch64-linux-android/release/libaether_core.so ../app/src/main/jniLibs/arm64-v8a/
cp target/armv7-linux-androideabi/release/libaether_core.so ../app/src/main/jniLibs/armeabi-v7a/
```
