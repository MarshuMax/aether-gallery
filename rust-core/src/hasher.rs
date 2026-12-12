use md5::{Digest as Md5Digest, Md5};
use ring::digest::{Context as RingContext, SHA1_FOR_LEGACY_USE_ONLY};
use serde::{Deserialize, Serialize};
use std::fs::File;
use std::io::{self, Read};
use std::os::unix::fs::FileExt;
use std::os::unix::io::FromRawFd;
use std::path::Path;

const HASH_BUF_SIZE: usize = 256 * 1024;
pub const KSS_BLOCK_SIZE: usize = 4 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct BlockDigest {
    pub sha1: String,
    pub md5: String,
    pub size: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct FileHashSummary {
    pub whole_sha1: String,
    pub total_size: u64,
    pub blocks: Vec<BlockDigest>,
}

pub fn to_lower_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

/// Duplicates a raw file descriptor with `FD_CLOEXEC` so the caller retains ownership of `raw_fd`.
pub fn dup_fd_cloexec(raw_fd: i32) -> io::Result<File> {
    if raw_fd < 0 {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid fd"));
    }
    let dup_fd = unsafe { libc::fcntl(raw_fd, libc::F_DUPFD_CLOEXEC, 0) };
    if dup_fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { File::from_raw_fd(dup_fd) })
}

/// Non-mutating `pread64`-backed reader over a `File`, starting from byte offset 0.
/// Never calls `lseek` and never alters the caller's open file description offset.
pub struct PreadReader {
    file: File,
    offset: u64,
    use_stream_fallback: bool,
}

impl PreadReader {
    pub fn from_raw_fd(raw_fd: i32) -> io::Result<Self> {
        let file = dup_fd_cloexec(raw_fd)?;
        Ok(Self {
            file,
            offset: 0,
            use_stream_fallback: false,
        })
    }

    pub fn from_file(file: File) -> Self {
        Self {
            file,
            offset: 0,
            use_stream_fallback: false,
        }
    }

    pub fn read_at_offset(&self, offset: u64, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            match self.file.read_at(buf, offset) {
                Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
                other => return other,
            }
        }
    }

    pub fn read_exact_at_offset(&self, mut offset: u64, mut buf: &mut [u8]) -> io::Result<()> {
        while !buf.is_empty() {
            match self.file.read_at(buf, offset) {
                Ok(0) => {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "unexpected EOF during pread",
                    ));
                }
                Ok(n) => {
                    offset += n as u64;
                    let tmp = buf;
                    buf = &mut tmp[n..];
                }
                Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            }
        }
        Ok(())
    }

    pub fn file_len(&self) -> io::Result<u64> {
        Ok(self.file.metadata()?.len())
    }
}

impl Read for PreadReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            if self.use_stream_fallback {
                match self.file.read(buf) {
                    Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    other => return other,
                }
            }
            match self.file.read_at(buf, self.offset) {
                Ok(n) => {
                    self.offset += n as u64;
                    return Ok(n);
                }
                Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) if e.raw_os_error() == Some(libc::ESPIPE) => {
                    // Non-seekable pipe/socket: switch to streaming read without lseek.
                    self.use_stream_fallback = true;
                    continue;
                }
                Err(e) => return Err(e),
            }
        }
    }
}

pub fn sha1_reader<R: Read>(mut reader: R) -> io::Result<(String, u64)> {
    let mut hasher = RingContext::new(&SHA1_FOR_LEGACY_USE_ONLY);
    let mut buf = vec![0u8; HASH_BUF_SIZE];
    let mut total = 0u64;
    loop {
        let n = match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => n,
            Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        };
        hasher.update(&buf[..n]);
        total += n as u64;
    }
    let digest = hasher.finish();
    Ok((to_lower_hex(digest.as_ref()), total))
}

pub fn sha1_file_path<P: AsRef<Path>>(path: P) -> io::Result<String> {
    let file = File::open(path)?;
    let (hex, _) = sha1_reader(file)?;
    Ok(hex)
}

/// Computes hardware-accelerated SHA-1 (`ring` ARMv8 Crypto Extensions) over `raw_fd`
/// using `pread64` from offset 0 without mutating the caller's open file offset.
pub fn sha1_raw_fd(raw_fd: i32) -> io::Result<String> {
    let reader = PreadReader::from_raw_fd(raw_fd)?;
    let (hex, _) = sha1_reader(reader)?;
    Ok(hex)
}

pub fn compute_kss_hashes_reader<R: Read>(
    mut reader: R,
    block_size: usize,
) -> io::Result<FileHashSummary> {
    let effective_block = block_size.max(1);
    let mut whole_sha1 = RingContext::new(&SHA1_FOR_LEGACY_USE_ONLY);
    let mut block_sha1 = RingContext::new(&SHA1_FOR_LEGACY_USE_ONLY);
    let mut block_md5 = Md5::new();
    let mut blocks = Vec::new();
    let mut buf = vec![0u8; 64 * 1024];

    let mut total_size: u64 = 0;
    let mut current_block_bytes: usize = 0;

    loop {
        let remaining = effective_block - current_block_bytes;
        let to_read = buf.len().min(remaining);
        let n = match reader.read(&mut buf[..to_read]) {
            Ok(0) => break,
            Ok(n) => n,
            Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        };
        let slice = &buf[..n];
        whole_sha1.update(slice);
        block_sha1.update(slice);
        block_md5.update(slice);
        current_block_bytes += n;
        total_size += n as u64;

        if current_block_bytes == effective_block {
            let b_sha1 = std::mem::replace(
                &mut block_sha1,
                RingContext::new(&SHA1_FOR_LEGACY_USE_ONLY),
            )
            .finish();
            blocks.push(BlockDigest {
                sha1: to_lower_hex(b_sha1.as_ref()),
                md5: to_lower_hex(&block_md5.finalize_reset()),
                size: current_block_bytes,
            });
            current_block_bytes = 0;
        }
    }

    if current_block_bytes > 0 {
        let b_sha1 = block_sha1.finish();
        blocks.push(BlockDigest {
            sha1: to_lower_hex(b_sha1.as_ref()),
            md5: to_lower_hex(&block_md5.finalize()),
            size: current_block_bytes,
        });
    }

    let whole = whole_sha1.finish();
    Ok(FileHashSummary {
        whole_sha1: to_lower_hex(whole.as_ref()),
        total_size,
        blocks,
    })
}

pub fn compute_kss_hashes_path<P: AsRef<Path>>(
    path: P,
    block_size: usize,
) -> io::Result<FileHashSummary> {
    let file = File::open(path)?;
    compute_kss_hashes_reader(file, block_size)
}

pub fn compute_kss_hashes_raw_fd(
    raw_fd: i32,
    block_size: usize,
) -> io::Result<FileHashSummary> {
    let reader = PreadReader::from_raw_fd(raw_fd)?;
    compute_kss_hashes_reader(reader, block_size)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Cursor, Seek, SeekFrom, Write};
    use std::os::unix::io::AsRawFd;

    #[test]
    fn sha1_matches_known_vector() {
        let (digest, len) = sha1_reader(Cursor::new(b"hello world")).unwrap();
        assert_eq!(len, 11);
        assert_eq!(digest, "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed");
    }

    #[test]
    fn sha1_raw_fd_preserves_caller_file_offset() {
        let path = std::env::temp_dir().join(format!("aether_fd_test_{}.bin", std::process::id()));
        {
            let mut f = File::create(&path).unwrap();
            f.write_all(b"hello world").unwrap();
        }
        let mut f = File::open(&path).unwrap();
        f.seek(SeekFrom::Start(4)).unwrap();

        let digest = sha1_raw_fd(f.as_raw_fd()).unwrap();
        assert_eq!(digest, "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed");

        // Caller's offset must remain untouched at byte 4!
        let pos = f.stream_position().unwrap();
        assert_eq!(pos, 4);
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn kss_block_hashing_splits_accurately() {
        let data = vec![0xABu8; 1024 + 300];
        let summary = compute_kss_hashes_reader(Cursor::new(&data), 1024).unwrap();
        assert_eq!(summary.total_size, 1324);
        assert_eq!(summary.blocks.len(), 2);
        assert_eq!(summary.blocks[0].size, 1024);
        assert_eq!(summary.blocks[1].size, 300);
        assert_eq!(summary.whole_sha1.len(), 40);
        assert_eq!(summary.blocks[0].md5.len(), 32);
    }
}
