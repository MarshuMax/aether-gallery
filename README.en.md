<!-- markdownlint-disable MD041 MD028 MD033 -->
<p align="center">
  <img src="docs/assets/logo.png" width="112" alt="Aether">
</p>

<h1 align="center">Aether</h1>

<p align="center">
  An independent Android gallery for Xiaomi / HyperOS devices: keep full originals intact in the cloud, keep thumbnails or free local storage on-device, without triggering two-way cloud deletion.
</p>

<p align="center">
  <a href="README.md">中文</a> · <a href="README.en.md">English</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-10--16%20(API%2029--35)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 10-16">
  <img src="https://img.shields.io/badge/Rust%20Core-16%20KB%20Aligned-DEA584?style=flat-square&logo=rust&logoColor=black" alt="Rust 16 KB Aligned">
  <a href="https://github.com/MarshuMax/aether-gallery/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/MarshuMax/aether-gallery/ci.yml?branch=main&style=flat-square&label=CI" alt="CI"></a>
  <a href="https://github.com/MarshuMax/aether-gallery/releases"><img src="https://img.shields.io/github/v/release/MarshuMax/aether-gallery?style=flat-square&color=2563EB" alt="Release"></a>
  <a href="https://linux.do/"><img src="https://img.shields.io/badge/LINUX-DO-FFB003?style=flat-square" alt="LINUX DO"></a>
</p>

> [!IMPORTANT]
> Aether is an unofficial, open-source third-party client and is not affiliated with, maintained by, or endorsed by Xiaomi Inc. Use it at your own risk, and always keep an independent backup of irreplaceable media before freeing local storage.

> [!IMPORTANT]
> Starting with v2.4.2, **Settings → Protect Cloud Originals** is **ON by default** (stored in memory only). While active, Aether blocks cloud trash, permanent purge, two-way deletion, and Android system trash requests that could propagate through HyperOS two-way sync—only allowing verified direct local release of backed-up originals. Temporarily unlocking resets automatically on process restart, sign-out, or cloud engine switch.

## Why This Project Exists

If you use Xiaomi Cloud Gallery on a Xiaomi phone, local storage eventually fills up. Once you dig into how HyperOS 4's stock "Optimize Storage / Photo Slimming" actually works (see the technical deep dive: [HyperOS 4 Gallery "Optimize Storage" & Cloud Sync Deletion Analysis (ZH)](https://notes.marshu.dpdns.org/hyperos4-gallery-cloud-slim-analysis/)), the stock sync and cleanup behavior turns out to be surprisingly restrictive:

- **Four rigid gates block storage optimization**: Auto-slimming stays idle whenever free storage is ≥ 30 GiB; newly shot photos and videos face a hard 14–30 day waiting period even after 100% cloud upload; background jobs require screen-off, Wi-Fi, > 20% battery, < 41°C board temperature, and a 14-day cooldown; and screenshots, social-app saves (resolution ≤ screen size), 200MP photos, and 8K media are silently skipped forever.
- **Two-way deletion with no "delete local only"**: Deleting a local original in the stock Gallery also trashes the cloud copy, and HyperOS 4 intercepts common external cleanup workarounds at the FUSE layer—making manual space cleanup nerve-wracking.
- **Compressed thumbnails mixed with originals**: Full originals, 50 KB JPEG previews, and transcoded 720p MP4s sit in the same folders. Stock thumbnails use multiple metadata formats—including EXIF `UserComment` JSON without `"ext"` (`{"sha1":"..."}`) and QuickTime `com.xiaomi.micloud.sha1` tags in MP4s—and missing them either mislabels previews as "Local Only" or risks uploading compressed copies back over cloud originals.

Aether exists to do one job cleanly: **upload untouched originals to the cloud, keep only lightweight thumbnails (or free local originals outright) on the phone—no 14–30 day wait, no 30 GiB lock, sync and reclaim space whenever you want without risking two-way cloud deletion, and pull the exact original back whenever you need it.**

## Demo Video

https://github.com/user-attachments/assets/f0332c9c-98a2-491c-87bb-d6bce1204ab6

## Screenshots

<p align="center">
  <img src="docs/assets/screenshot-timeline.png" width="23%" alt="Timeline and 4-state filters">
  <img src="docs/assets/screenshot-release.png" width="23%" alt="Safe local space release">
  <img src="docs/assets/screenshot-albums.png" width="23%" alt="Albums and cloud coverage">
  <img src="docs/assets/screenshot-settings.png" width="23%" alt="Dual cloud engines and protection settings">
</p>

## Quick Start

1. **Install the APK**
   - Download the signed APK for your device from [Releases](https://github.com/MarshuMax/aether-gallery/releases) and install it directly: pick `arm64-v8a` for modern Xiaomi/Android phones, or `universal` if unsure.
2. **Grant Required Permissions**
   - Grant **Photos & Videos** and **Access Media Location** (`ACCESS_MEDIA_LOCATION`). On Android 10+, without media-location access the OS strips EXIF GPS bytes on read; Aether refuses to upload redacted copies.
   - To release local originals directly in Xiaomi Cloud Gallery mode without touching Android's trash, also grant **All Files Access** (`MANAGE_EXTERNAL_STORAGE`) and turn on **Allow direct release of local originals** in Settings.
3. **Sign In to Your Xiaomi Account**
   - Sign in via built-in WebView, QR code, or SMS. Aether defaults to **Xiaomi Cloud Gallery mode** (`i.mi.com/gallery/`, reusing the stock cloud index and thumbnails). If you want complete isolation from stock Gallery sync, switch to **Xiaomi Cloud Drive mode** (`/PhotoVault/`).
4. **Wait for Initial Local Scan & Cloud Backfill**
   - On first login, local MediaStore scanning and full cloud library indexing run progressively in the background. Uploads and system-trash actions stay locked until the cloud index is complete.
5. **Free Local Space or Back Up New Media**
   - **Free local originals**: Switch to the **Releasable (Both)** filter tab, pick synced items, and confirm. Before touching any local file, Aether streams the remote original from CDN and checks exact byte length and SHA-1, then removes the local file directly without entering Android's trash.
   - **Upload new local media**: Switch to **Local Only** (detected Xiaomi thumbnails and slimmed MP4s are excluded here) and upload manually or enable per-album auto-backup. Every upload—including rapid-dedup hits—is read back from CDN to confirm intact bytes before being marked synced.
   - **Download originals on demand**: Browse **Cloud Only** via small thumbnails and tap **Download Original** whenever needed. Downloads are written to a new pending MediaStore file, SHA-1 verified before publishing, and never overwrite existing files in place.

## Features

| Area | Details |
| --- | --- |
| Xiaomi thumbnail detection | Recognizes official JPEG/PNG/WebP/HEIC thumbnails (both `{"ext","sha1"}` and `{"sha1"}`-only EXIF `UserComment`) and transcoded MP4s (`com.xiaomi.micloud.sha1` & `MiCloudSHA1`). Keeps compressed previews out of **Local Only** and blocks re-upload |
| 4-state filtering | Quick filter bar for `All`, `Releasable (Both)`, `Local Only`, and `Cloud Only`, with per-tile storage badges and album coverage bars |
| Dual cloud engines | Switch between **Xiaomi Cloud Gallery** (`i.mi.com/gallery/`) and **Xiaomi Cloud Drive** (`i.mi.com/drive/v2` under `/PhotoVault/`) |
| Full CDN readback verification | Streams and SHA-1-verifies the remote object from CDN after every upload (fresh or rapid) and before every local release without creating duplicate files on disk |
| Default cloud protection lock | **Protect Cloud Originals** starts enabled on every process launch and blocks cloud trash, purge, two-way deletion, and HyperOS-propagating Android trash |
| Filename collision & overwrite guard | Blocks uploading a file whose name collides with a different-content cloud original in either engine, and pins file size + SHA-1 before network I/O |
| HyperOS-style timeline | Fast timeline scrubber with year/month milestones, on-demand EXIF/video GPS reverse-geocoded date headers, Motion Photo playback, and streaming cloud video |
| Rust native core | `libaether_core.so` handles hardware-accelerated `ring` SHA-1, O(1) `pread64` EXIF/ISOBMFF header parsing, TLS 1.3 HTTP/KSS I/O, and atomic POSIX release, 16 KB ELF aligned for Android 15+ |

## How It Works

```text
Local MediaStore (public Images & Video only; never touches secretAlbum)
   │
   ├─► Rust Native Core (libaether_core.so, 16 KB aligned)
   │     ├─ Header parsing: EXIF 0x9286 UserComment / MP4 com.xiaomi.micloud.sha1
   │     ├─ Hardware-accelerated streaming SHA-1 (ring + pread64)
   │     └─ TLS 1.3 direct sync / KSS chunked upload / zero-trash POSIX release
   │
   ├─► Room v5 Index & Reconciler (UnifiedReconciler)
   │     ├─ Exact match (SHA-1 + Size)       ─► Both (Releasable)
   │     ├─ Slim thumbnail (isSlimThumbnail) ─► Attached to Cloud Only, never in Local Only
   │     └─ Unreadable header (pending)      ─► Deferred until next scan, never uploaded
   │
   └─► Dual Xiaomi Cloud Backends (i.mi.com)
         ├─ Xiaomi Cloud Gallery (/gallery/): shares stock index & thumbnails
         └─ Xiaomi Cloud Drive (/drive/v2): isolated under /PhotoVault/
```

## Safety Boundaries & Trade-Offs

- **Wi-Fi bandwidth**: Full CDN readback after every upload and before every local release uses download traffic roughly equal to the verified originals. Use Wi-Fi for batch backup and space release. Browsing cloud photos only loads small thumbnails.
- **No in-place overwrite on download**: Downloading an original always saves a new MediaStore file and verifies its SHA-1 before clearing `IS_PENDING`, leaving any existing local file untouched (Android appends a suffix on name collision).
- **No silent background cloud deletion**: Interrupted or failed cloud deletes are never queued or replayed on later refreshes or logins. Merged items with multiple cloud copies are blocked from deletion.
- **Private album isolation**: Aether only queries public `MediaStore.Images` and `MediaStore.Video` and never accesses `MIUI/Gallery/cloud/secretAlbum` or `.sa`/`.sav`/`.lsa` encrypted files.
- **Stock Gallery thumbnail sync**: Whether stock Xiaomi Gallery automatically displays cloud thumbnails after a direct local release depends on your device, HyperOS version, and sync settings. Verify with 1–2 independently backed-up test photos first.

## Module Layout

| Module | Description |
| --- | --- |
| `:app` | Android client (Kotlin, Jetpack Compose, Material 3, Room v5, Coil, Media3 ExoPlayer, WorkManager) — 46 unit tests |
| `:core:micloud` | Pure JVM Kotlin library for `CloudStorageProvider`, Xiaomi auth / `passToken` renewal, and Gallery + Drive protocols — 56 unit tests |
| `rust-core` | Native Rust library (`libaether_core.so`) for SHA-1, EXIF/MP4 parsing, HTTP/KSS I/O, and atomic release — 33 unit tests |

## Local Build & Tests

Requires **JDK 21** and **Android SDK 35 (Build Tools 35.0.0)**; rebuilding the native Rust libraries also requires **Android NDK** and **Rust**.

```bash
# 1. Run the full test suite (Rust 33 + :core:micloud 56 + :app 46 = 135)
cargo test --manifest-path rust-core/Cargo.toml
./gradlew :core:micloud:test :app:testDebugUnitTest

# 2. Build Release APKs (16 KB aligned arm64-v8a & armeabi-v7a .so are bundled)
./gradlew :app:assembleRelease                        # Standard Release APK (com.midrive.gallery)
./gradlew -PaetherAbiSplits=true :app:assembleRelease # Per-ABI splits + universal APK
```

Release builds do not silently sign with a debug key. Align and sign externally with Android Build Tools 35+:

```bash
zipalign -P 16 4 app/build/outputs/apk/release/app-release-unsigned.apk aligned.apk
apksigner sign --ks "$AETHER_KEYSTORE" --ks-key-alias "$AETHER_ALIAS" --out Aether.apk aligned.apk
apksigner verify --verbose --print-certs Aether.apk
zipalign -c -P 16 4 Aether.apk
```

Optional Rust cross-compilation (see [`rust-core/.cargo/config.toml.example`](rust-core/.cargo/config.toml.example)):

```bash
cd rust-core
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi
cp target/aarch64-linux-android/release/libaether_core.so ../app/src/main/jniLibs/arm64-v8a/
cp target/armv7-linux-androideabi/release/libaether_core.so ../app/src/main/jniLibs/armeabi-v7a/
```

## Further Reading & Community

- [HyperOS 4 Gallery "Optimize Storage" & Cloud Sync Deletion Analysis (ZH)](https://notes.marshu.dpdns.org/hyperos4-gallery-cloud-slim-analysis/) — Static analysis and on-device testing of HyperOS 4's stock Xiaomi Gallery, documenting the 4 slimming gates, silent skip rules, two-way deletion behavior, and common pitfalls.
- [LINUX DO](https://linux.do/) — Community discussion and feedback on LINUX DO.
