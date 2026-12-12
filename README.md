# Aether Gallery (`com.midrive.gallery`)

> 面向小米 / HyperOS 设备的独立 Android 相册（Kotlin + Jetpack Compose + Rust JNI 核心），解决原版相册“双向联动删除”痛点，提供**单向安全释放本地原图（原地保留高清缩略图）**、**三态视图筛选**、**双云端引擎切换**与 **HyperOS 4 风格时间轴滑块定位**。

## 核心特性（v2.4.0）

- **双云端存储引擎无缝切换**
  - **小米云相册引擎（默认）**：直连 `i.mi.com/gallery/` 官方云相册，复用原相册云端索引与缩略图体系，上传与下载原图均与官方相册互通。
  - **小米云盘引擎（独立网盘）**：直连 `i.mi.com/drive/v2` 备份至 `/PhotoVault/`，与系统相册双向同步完全解耦，支持客户端 WebP 缩略图缓存。
- **安全三选一删除与「原地瘦身」释放空间**
  - **仅删本地原图 · 保留云端**：释放前实时向云端核验远端文件存在性、有效体积与强匹配（SHA-1 / 尺寸），原地替换为高质量缩略图并写入隐藏标记避免二次重复扫描与上传，不触发系统回收站误删云端。
  - **仅删云端 · 保留本地**：先写入本地防重传黑名单（`upload_exclusion_list`），再软删至云端回收站。
  - **本地与云端一起删除**：二次确认 + Outbox 持久化队列，断网自动重试。
- **四态快速筛选**：`全部` / `可释放（双端均有）` / `仅本地` / `仅云端`，并在卡片与相册页展示直观的存储统计柱状图、同步进度条与通知栏实时进度。
- **HyperOS 4 时间轴快速定位**：右侧动态方向胶囊滑块 + 悬浮毛玻璃「时间 · 拍摄地点/相册 · 列表进度」气泡 + 年/月比例标尺 + 按需 EXIF/视频 GPS 逆地理编码日期标题（`5月26日 | 北京市, 顺义区`）。
- **Rust 原生核心 (`rust-core`)**：基于 JNI 的流式 SHA-1/MD5/分段校验、KSS 分片元数据计算与防误删对账核验，双架构（`arm64-v8a` / `armeabi-v7a`）已按 Android 15+ 要求完成 16 KB (`0x4000`) ELF 对齐。
- **隐私安全边界**：仅扫描 Android 公共 `MediaStore.Images` / `MediaStore.Video`，天然隔离、绝不触碰原版小米相册的 `MIUI/Gallery/cloud/secretAlbum` 私密相册目录及 `.sa`/`.sav`/`.lsa` 加密文件。

## 模块结构

| 模块 | 说明 |
| --- | --- |
| `:app` | Android 客户端（Jetpack Compose + Material 3 + Room v4 + Coil + Media3 ExoPlayer + WorkManager），含 29 项单元测试 |
| `:core:micloud` | 纯 JVM Kotlin 模块，封装 `CloudStorageProvider` 抽象、小米账号登录/无感续期（`passToken`）及云相册/云盘双协议客户端，含 44 项 MockWebServer 单元测试 |
| `rust-core` | Rust 原生静态/动态库（`libaether_core.so`），含 26 项核心逻辑单元测试 |

## 本地构建与测试

### 运行全部单元测试（99 项）

```bash
# Kotlin 单元测试（:core:micloud 44 + :app 29）
./gradlew :core:micloud:test :app:testDebugUnitTest

# Rust 核心单元测试（26）
cargo test --manifest-path rust-core/Cargo.toml
```

### 构建 Release APK

仓库已内置最新编译好的 16 KB 对齐 `app/src/main/jniLibs/*/libaether_core.so`，配置好 Android SDK（`local.properties`）后可直接构建：

```bash
./gradlew :app:assembleRelease
```

输出路径：`app/build/outputs/apk/release/app-release.apk`

### 重新编译 Rust JNI 库（可选）

参考 [`rust-core/.cargo/config.toml.example`](rust-core/.cargo/config.toml.example) 配置本地 Android NDK 路径后执行：

```bash
cd rust-core
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi
cp target/aarch64-linux-android/release/libaether_core.so ../app/src/main/jniLibs/arm64-v8a/
cp target/armv7-linux-androideabi/release/libaether_core.so ../app/src/main/jniLibs/armeabi-v7a/
```
