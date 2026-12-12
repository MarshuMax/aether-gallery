use std::fs::{self, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

pub const GC_TMP_PREFIX: &str = ".midrive_gc_";
pub const GC_TMP_SUFFIX: &str = ".tmp";
static TOKEN_COUNTER: AtomicU64 = AtomicU64::new(1);

fn next_unique_token() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    let pid = std::process::id() & 0xffff;
    let seq = TOKEN_COUNTER.fetch_add(1, Ordering::Relaxed);
    format!(
        "{:04x}{:08x}{:04x}",
        pid as u16,
        (nanos & 0xffff_ffff) as u32,
        (seq & 0xffff) as u16
    )
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ReleaseOutcome {
    pub freed_bytes: u64,
    pub needs_sweep: bool,
}

/// Xiaomi HyperOS `CleanFileScanner`-compatible native zero-trash local file release:
/// 1. `symlink_metadata` check (never follows symlinks).
/// 2. Atomic POSIX `rename` in the same directory to `.midrive_gc_<token>.tmp`
///    (dot-hidden `/.` + non-media `.tmp` -> skipped by `ExternalScanResolver`).
/// 3. Immediate 0-byte `ftruncate` (`set_len(0)`) freeing 100% of disk blocks.
/// 4. Direct POSIX `unlink` (`remove_file`) bypassing File Explorer & MediaStore trash.
/// 5. If BOTH truncate AND unlink fail, rolls back `rename` and returns an error instead
///    of stranding an invisible multi-GB `.tmp` file.
///
/// NOTE: Deliberately does NOT call `fs::read_dir(parent)` per file (which caused O(N^2)
/// FUSE freezes when batch-releasing in 20K-photo `DCIM/Camera/` directories). Call
/// [sweep_stale_gc_temps] once per unique parent directory at batch end only if needed.
pub fn release_file_hide_truncate_unlink<P: AsRef<Path>>(path: P) -> io::Result<ReleaseOutcome> {
    let disk_path = path.as_ref();
    let meta = fs::symlink_metadata(disk_path)?;
    if !meta.file_type().is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "target is not a regular file",
        ));
    }
    let parent = disk_path
        .parent()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "target has no parent dir"))?;
    let original_size = meta.len();

    let token = next_unique_token();
    let hidden_tmp = parent.join(format!("{GC_TMP_PREFIX}{token}{GC_TMP_SUFFIX}"));

    // Step 1: Atomic same-directory rename to hidden non-media path.
    fs::rename(disk_path, &hidden_tmp)?;

    // Step 2: Zero-byte truncate immediately frees all blocks (including multi-GB MP4 videos).
    let truncated = OpenOptions::new()
        .write(true)
        .open(&hidden_tmp)
        .and_then(|f| f.set_len(0))
        .is_ok();

    // Step 3: Direct POSIX unlink.
    let unlinked = fs::remove_file(&hidden_tmp).is_ok();

    // Safety guard: NEVER silently strand a non-zero hidden file on disk!
    if !truncated && !unlinked {
        let _ = fs::rename(&hidden_tmp, disk_path);
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "failed to truncate or unlink hidden temp file; rolled back",
        ));
    }

    Ok(ReleaseOutcome {
        freed_bytes: original_size,
        needs_sweep: !unlinked,
    })
}

/// Sweeps any leftover 0-byte `.midrive_gc_*.tmp` files in `dir` ONCE at the end of a batch.
pub fn sweep_stale_gc_temps<P: AsRef<Path>>(dir: P) -> usize {
    let mut removed = 0usize;
    if let Ok(entries) = fs::read_dir(dir) {
        for entry in entries.flatten() {
            if let Some(name) = entry.file_name().to_str() {
                if name.starts_with(GC_TMP_PREFIX) && name.ends_with(GC_TMP_SUFFIX) {
                    if let Ok(m) = fs::symlink_metadata(entry.path()) {
                        if m.file_type().is_file() && m.len() == 0 && fs::remove_file(entry.path()).is_ok() {
                            removed += 1;
                        }
                    }
                }
            }
        }
    }
    removed
}

/// Atomically replaces `target_path` from `source_path` preserving `target_path`'s original mtime.
///
/// Safety guarantees:
/// - Rejects symlinks on `target_path` so an attacker/stale symlink can never be clobbered.
/// - Rejects same `(dev, ino)` source/target so a file can never self-truncate.
/// - Streams into a same-directory hidden temp file (`.midrive_restore_<token>.tmp`), calls
///   `flush()` + `sync_all()` + `set_modified()`, then atomically `rename()`s onto `target_path`.
/// - On ANY error (e.g. ENOSPC, EIO, permission denied), deletes the staging temp file and leaves
///   `target_path` completely untouched regardless of file size (no 2 MiB backup cap).
pub fn restore_file_in_place<P: AsRef<Path>, Q: AsRef<Path>>(
    target_path: P,
    source_path: Q,
) -> io::Result<u64> {
    let target = target_path.as_ref();
    let source = source_path.as_ref();

    let src_meta = fs::metadata(source)?;
    if !src_meta.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "source is not a regular file",
        ));
    }
    let dst_meta_opt = fs::symlink_metadata(target).ok();
    if let Some(ref dm) = dst_meta_opt {
        if !dm.file_type().is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "target is not a regular file (refusing symlink/directory)",
            ));
        }
        if src_meta.dev() == dm.dev() && src_meta.ino() == dm.ino() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "source and target refer to the same file",
            ));
        }
    }

    let parent = target
        .parent()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "target has no parent dir"))?;
    let prev_mtime = dst_meta_opt.as_ref().and_then(|m| m.modified().ok());

    let token = next_unique_token();
    let stage_tmp = parent.join(format!(".midrive_restore_{token}{GC_TMP_SUFFIX}"));

    let stage_result = (|| -> io::Result<u64> {
        let mut src = fs::File::open(source)?;
        let mut dst = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&stage_tmp)?;

        let mut buf = vec![0u8; 256 * 1024];
        let mut total = 0u64;
        loop {
            let n = match src.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => n,
                Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            };
            let mut written = 0usize;
            while written < n {
                match dst.write(&buf[written..n]) {
                    Ok(0) => {
                        return Err(io::Error::new(
                            io::ErrorKind::WriteZero,
                            "short write during atomic restore",
                        ));
                    }
                    Ok(w) => written += w,
                    Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    Err(e) => return Err(e),
                }
            }
            total += n as u64;
        }
        let expected_len = src_meta.len();
        if total == 0 || total != expected_len {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                format!("short copy during atomic restore: copied={total}, expected={expected_len}"),
            ));
        }
        dst.flush()?;
        dst.sync_all()?;

        if let Some(mtime) = prev_mtime {
            let _ = dst.set_modified(mtime);
        }
        drop(dst);

        fs::rename(&stage_tmp, target)?;
        Ok(total)
    })();

    if stage_result.is_err() {
        let _ = fs::remove_file(&stage_tmp);
    }

    stage_result
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn hide_truncate_unlink_works_without_per_file_dir_scan() {
        let dir = std::env::temp_dir().join(format!("aether_fs_test_{}", next_unique_token()));
        fs::create_dir_all(&dir).unwrap();
        let photo = dir.join("MVIMG_test.jpg");
        let video = dir.join("VID_test.mp4");
        let stale = dir.join(format!("{GC_TMP_PREFIX}old001{GC_TMP_SUFFIX}"));
        let keep = dir.join("KEEP.jpg");

        fs::write(&photo, vec![0x5Au8; 64 * 1024]).unwrap();
        fs::write(&video, vec![0x3Cu8; 128 * 1024]).unwrap();
        fs::write(&stale, b"").unwrap();
        fs::write(&keep, b"stay").unwrap();

        let r1 = release_file_hide_truncate_unlink(&photo).unwrap();
        let r2 = release_file_hide_truncate_unlink(&video).unwrap();
        assert_eq!(r1.freed_bytes, 64 * 1024);
        assert_eq!(r2.freed_bytes, 128 * 1024);
        assert!(!r1.needs_sweep);
        assert!(!photo.exists());
        assert!(!video.exists());
        // Stale temp untouched until explicit batch-end sweep
        assert!(stale.exists());
        assert_eq!(sweep_stale_gc_temps(&dir), 1);
        assert!(!stale.exists());
        assert!(keep.exists());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn restore_in_place_is_atomic_preserves_mtime_and_rejects_self_or_missing_src() {
        let dir = std::env::temp_dir().join(format!("aether_restore_test_{}", next_unique_token()));
        fs::create_dir_all(&dir).unwrap();
        let dst = dir.join("thumb.jpg");
        let src = dir.join("orig.jpg");
        let missing = dir.join("does_not_exist.jpg");
        let original_thumb = vec![0x42u8; 3 * 1024 * 1024]; // > 2 MiB
        fs::write(&dst, &original_thumb).unwrap();
        let old_time = UNIX_EPOCH + Duration::from_secs(1_700_000_000);
        OpenOptions::new()
            .write(true)
            .open(&dst)
            .unwrap()
            .set_modified(old_time)
            .unwrap();

        // Self-overwrite must be rejected without corrupting dst
        assert!(restore_file_in_place(&dst, &dst).is_err());
        assert_eq!(fs::read(&dst).unwrap(), original_thumb);

        // Missing source must fail cleanly without touching >2 MiB dst or leaving temp files
        assert!(restore_file_in_place(&dst, &missing).is_err());
        assert_eq!(fs::read(&dst).unwrap(), original_thumb);

        let payload = vec![0x77u8; 90_000];
        fs::write(&src, &payload).unwrap();

        let written = restore_file_in_place(&dst, &src).unwrap();
        assert_eq!(written, 90_000);
        assert_eq!(fs::read(&dst).unwrap(), payload);
        let restored_meta = fs::metadata(&dst).unwrap();
        assert_eq!(restored_meta.modified().unwrap(), old_time);

        // No leftover .midrive_restore_*.tmp files
        let leftovers: Vec<_> = fs::read_dir(&dir)
            .unwrap()
            .flatten()
            .filter(|e| e.file_name().to_string_lossy().starts_with(".midrive_restore_"))
            .collect();
        assert!(leftovers.is_empty());

        let _ = fs::remove_dir_all(&dir);
    }
}
