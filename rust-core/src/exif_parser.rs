use crate::hasher::PreadReader;
use base64::engine::{DecodePaddingMode, GeneralPurpose, GeneralPurposeConfig};
use base64::Engine;
use std::fs::File;
use std::io;
use std::path::Path;

const MAX_EXIF_PAYLOAD_BYTES: usize = 512 * 1024;
const MAX_MP4_META_SCAN_BYTES: usize = 2 * 1024 * 1024;
const MAX_XMP_SCAN_BYTES: usize = 256 * 1024;
const MAX_CONTAINER_CHUNKS: usize = 4096;
const TAG_EXIF_IFD_POINTER: u16 = 0x8769;
const TAG_USER_COMMENT: u16 = 0x9286;

const BASE64_LENIENT: GeneralPurpose = GeneralPurpose::new(
    &base64::alphabet::STANDARD,
    GeneralPurposeConfig::new().with_decode_padding_mode(DecodePaddingMode::Indifferent),
);

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SlimDetectResult {
    /// Confirmed Xiaomi slim/official thumbnail carrying the original 40-char lowercase SHA-1.
    Found(String),
    /// Supported container parsed cleanly with no Xiaomi slim SHA-1 tag (skip redundant JVM parse).
    NoneParsed,
    /// Unreadable or unsupported container format.
    Unsupported,
}

/// Validates a 40-char lowercase hexadecimal SHA-1 string.
pub fn is_valid_sha1(s: &str) -> bool {
    s.len() == 40 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// Parses Xiaomi Gallery's `UserCommentData` payload (raw UTF-8 JSON `{"sha1":"..."}` /
/// `{"ext":"jpg","sha1":"..."}` or padded/unpadded Base64-encoded JSON).
/// Accepts only strict Xiaomi JSON objects whose keys are a subset of `{"sha1", "ext"}`
/// so arbitrary bare 40-hex camera/editor comments are never misclassified as slim thumbnails.
pub fn parse_xiaomi_slim_sha1(user_comment: &str) -> Option<String> {
    parse_xiaomi_slim_sha1_with_mode(user_comment, false)
}

/// Parses Xiaomi Gallery's `UserCommentData` payload with configurable `"ext"` strictness:
/// - `require_ext = false`: used for TIFF EXIF `UserComment` (`0x9286`) and MP4 `data` atoms
///   where real Xiaomi slimmed JPEGs frequently omit `"ext"` (`{"sha1":"<40-hex>"}`).
/// - `require_ext = true`: used for JPEG `COM (0xFE)` comment segments where BOTH valid non-empty
///   `"ext"` and `"sha1"` are required so third-party comments never false-match.
pub fn parse_xiaomi_slim_sha1_with_mode(user_comment: &str, require_ext: bool) -> Option<String> {
    let cleaned = user_comment.replace('\0', "");
    let cleaned = cleaned
        .trim()
        .strip_prefix("ASCII")
        .unwrap_or(cleaned.trim())
        .trim();
    if cleaned.is_empty() {
        return None;
    }

    if let Some(json_slice) = extract_json_substring(cleaned) {
        if let Some(sha1) = parse_sha1_from_json(json_slice, require_ext) {
            return Some(sha1);
        }
    }

    // Xiaomi UserCommentData also supports Base64-encoded JSON payloads (padded or unpadded).
    let compact: String = cleaned.chars().filter(|c| !c.is_whitespace()).collect();
    if let Ok(decoded_bytes) = BASE64_LENIENT.decode(compact.as_bytes()) {
        if let Ok(decoded_str) = String::from_utf8(decoded_bytes) {
            if let Some(json_slice) = extract_json_substring(&decoded_str) {
                if let Some(sha1) = parse_sha1_from_json(json_slice, require_ext) {
                    return Some(sha1);
                }
            }
        }
    }
    None
}

fn extract_json_substring(raw: &str) -> Option<&str> {
    let start = raw.find('{')?;
    let end = raw.rfind('}')?;
    if end <= start {
        return None;
    }
    Some(&raw[start..=end])
}

fn parse_sha1_from_json(json_str: &str, require_ext: bool) -> Option<String> {
    let v: serde_json::Value = serde_json::from_str(json_str).ok()?;
    let obj = v.as_object()?;
    if !obj.keys().all(|k| k == "sha1" || k == "ext") {
        return None;
    }
    match obj.get("ext") {
        None | Some(serde_json::Value::Null) => {
            if require_ext {
                return None;
            }
        }
        Some(ext_val) => {
            let ext = ext_val.as_str()?.trim();
            if ext.is_empty() {
                if require_ext {
                    return None;
                }
            } else if ext.len() > 16
                || ext
                    .chars()
                    .any(|c| c.is_whitespace() || c == '/' || c == '\\')
            {
                return None;
            }
        }
    }
    let sha1 = obj.get("sha1")?.as_str()?.trim().to_ascii_lowercase();
    if is_valid_sha1(&sha1) {
        Some(sha1)
    } else {
        None
    }
}

/// Detects Xiaomi slim thumbnail / transcoded video SHA-1 from a file path
/// (JPEG, PNG including post-IDAT `eXIf`, WebP including post-VP8 `EXIF`, HEIC/HEIF, MP4 `MiCloudSHA1`).
pub fn detect_slim_sha1_path_tristate<P: AsRef<Path>>(path: P) -> SlimDetectResult {
    let Ok(file) = File::open(path) else {
        return SlimDetectResult::Unsupported;
    };
    let reader = PreadReader::from_file(file);
    detect_slim_sha1_pread(&reader)
}

/// Non-mutating `pread64` slim SHA-1 detector over an Android `ParcelFileDescriptor` fd.
pub fn detect_slim_sha1_raw_fd_tristate(raw_fd: i32) -> SlimDetectResult {
    let Ok(reader) = PreadReader::from_raw_fd(raw_fd) else {
        return SlimDetectResult::Unsupported;
    };
    detect_slim_sha1_pread(&reader)
}

pub fn detect_slim_sha1_path<P: AsRef<Path>>(path: P) -> Option<String> {
    match detect_slim_sha1_path_tristate(path) {
        SlimDetectResult::Found(s) => Some(s),
        _ => None,
    }
}

pub fn detect_slim_sha1_raw_fd(raw_fd: i32) -> Option<String> {
    match detect_slim_sha1_raw_fd_tristate(raw_fd) {
        SlimDetectResult::Found(s) => Some(s),
        _ => None,
    }
}

/// In-memory byte slice helper (used for tests and fast header checks).
pub fn detect_slim_sha1_bytes(data: &[u8]) -> Option<String> {
    match detect_slim_sha1_slice(data) {
        SlimDetectResult::Found(s) => Some(s),
        _ => None,
    }
}

fn detect_slim_sha1_slice(data: &[u8]) -> SlimDetectResult {
    let len = data.len() as u64;
    let read_at = |off: u64, buf: &mut [u8]| -> io::Result<usize> {
        let start = usize::try_from(off).unwrap_or(usize::MAX);
        if start >= data.len() {
            return Ok(0);
        }
        let n = buf.len().min(data.len() - start);
        buf[..n].copy_from_slice(&data[start..start + n]);
        Ok(n)
    };
    detect_slim_sha1_random_access(len, &read_at)
}

fn detect_slim_sha1_pread(reader: &PreadReader) -> SlimDetectResult {
    let Ok(len) = reader.file_len() else {
        return SlimDetectResult::Unsupported;
    };
    let read_at = |off: u64, buf: &mut [u8]| -> io::Result<usize> {
        reader.read_at_offset(off, buf)
    };
    detect_slim_sha1_random_access(len, &read_at)
}

fn read_exact_ra<F>(read_at: &F, mut offset: u64, mut buf: &mut [u8]) -> bool
where
    F: Fn(u64, &mut [u8]) -> io::Result<usize>,
{
    while !buf.is_empty() {
        match read_at(offset, buf) {
            Ok(0) => return false,
            Ok(n) => {
                offset = match offset.checked_add(n as u64) {
                    Some(v) => v,
                    None => return false,
                };
                let tmp = buf;
                buf = &mut tmp[n..];
            }
            Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return false,
        }
    }
    true
}

fn detect_slim_sha1_random_access<F>(file_len: u64, read_at: &F) -> SlimDetectResult
where
    F: Fn(u64, &mut [u8]) -> io::Result<usize>,
{
    if file_len < 12 {
        return SlimDetectResult::Unsupported;
    }
    let mut magic = [0u8; 16];
    // Compare/clamp in u64 BEFORE casting to usize so 32-bit ARM never truncates >= 4 GiB files!
    let head_len = file_len.min(16) as usize;
    if !read_exact_ra(read_at, 0, &mut magic[..head_len]) {
        return SlimDetectResult::Unsupported;
    }

    if magic[0] == 0xFF && magic[1] == 0xD8 {
        return scan_jpeg_exif(file_len, read_at);
    }
    if head_len >= 8 && &magic[0..8] == b"\x89PNG\r\n\x1a\n" {
        return scan_png_exif(file_len, read_at);
    }
    if head_len >= 12 && &magic[0..4] == b"RIFF" && &magic[8..12] == b"WEBP" {
        return scan_webp_exif(file_len, read_at);
    }
    if head_len >= 12 && &magic[4..8] == b"ftyp" {
        let is_heif_brand = matches!(
            &magic[8..12],
            b"heic" | b"heix" | b"hevc" | b"hevx" | b"mif1" | b"msf1" | b"avif" | b"avis"
        );
        return scan_isobmff(file_len, is_heif_brand, read_at);
    }
    SlimDetectResult::Unsupported
}

fn scan_jpeg_exif<F>(file_len: u64, read_at: &F) -> SlimDetectResult
where
    F: Fn(u64, &mut [u8]) -> io::Result<usize>,
{
    const MAX_JPEG_FILL_BYTES: usize = 1024;
    let mut pos: u64 = 2;
    let mut header_buf = [0u8; 4];

    for _ in 0..MAX_CONTAINER_CHUNKS {
        if pos + 2 > file_len {
            // Reached EOF without SOS (0xDA) or EOI (0xD9) -> truncated JPEG.
            return SlimDetectResult::Unsupported;
        }
        let mut b = [0u8; 1];
        if !read_exact_ra(read_at, pos, &mut b) {
            return SlimDetectResult::Unsupported;
        }
        if b[0] != 0xFF {
            // Out of marker sync (corrupt or unexpected data before SOS/EOI).
            return SlimDetectResult::Unsupported;
        }
        let mut found_marker = false;
        for _ in 0..MAX_JPEG_FILL_BYTES {
            if pos >= file_len || !read_exact_ra(read_at, pos, &mut b) {
                return SlimDetectResult::Unsupported;
            }
            pos += 1;
            if b[0] != 0xFF {
                found_marker = true;
                break;
            }
        }
        if !found_marker {
            return SlimDetectResult::Unsupported;
        }
        let marker = b[0];
        if marker == 0xDA || marker == 0xD9 {
            // SOS or EOI: metadata ends cleanly.
            return SlimDetectResult::NoneParsed;
        }
        if marker == 0x00 {
            // Stuffed 0xFF 0x00 byte outside entropy scan = out-of-sync/corrupt.
            return SlimDetectResult::Unsupported;
        }
        if marker == 0x01 || (0xD0..=0xD8).contains(&marker) {
            continue;
        }
        if pos + 2 > file_len || !read_exact_ra(read_at, pos, &mut header_buf[..2]) {
            return SlimDetectResult::Unsupported;
        }
        let seg_len = u16::from_be_bytes([header_buf[0], header_buf[1]]) as u64;
        let Some(seg_end) = pos.checked_add(seg_len) else {
            return SlimDetectResult::Unsupported;
        };
        if seg_len < 2 || seg_end > file_len {
            return SlimDetectResult::Unsupported;
        }
        if marker == 0xE1 && seg_len > 8 && seg_len <= (MAX_EXIF_PAYLOAD_BYTES + 2) as u64 {
            let payload_len = (seg_len - 2) as usize;
            let mut payload = vec![0u8; payload_len];
            if !read_exact_ra(read_at, pos + 2, &mut payload) {
                return SlimDetectResult::Unsupported;
            }
            if payload.len() > 6 && &payload[0..6] == b"Exif\0\0" {
                if let Some(sha1) = extract_slim_sha1_from_tiff(&payload[6..]) {
                    return SlimDetectResult::Found(sha1);
                }
            }
        } else if marker == 0xFE && seg_len > 2 && seg_len <= (64 * 1024) as u64 {
            let payload_len = (seg_len - 2) as usize;
            let mut payload = vec![0u8; payload_len];
            if !read_exact_ra(read_at, pos + 2, &mut payload) {
                return SlimDetectResult::Unsupported;
            }
            let comment = String::from_utf8_lossy(&payload);
            // JPEG COM segments require explicit non-empty `"ext"` + `"sha1"` to prevent false matches.
            if let Some(sha1) = parse_xiaomi_slim_sha1_with_mode(&comment, true) {
                return SlimDetectResult::Found(sha1);
            }
        }
        pos = seg_end;
    }
    // Exhausted MAX_CONTAINER_CHUNKS without reaching SOS/EOI -> allow fallback.
    SlimDetectResult::Unsupported
}

fn scan_png_exif<F>(file_len: u64, read_at: &F) -> SlimDetectResult
where
    F: Fn(u64, &mut [u8]) -> io::Result<usize>,
{
    let mut pos: u64 = 8;
    let mut hdr = [0u8; 8];
    let mut saw_chunk = false;

    for _ in 0..MAX_CONTAINER_CHUNKS {
        if pos == file_len {
            return if saw_chunk {
                SlimDetectResult::NoneParsed
            } else {
                SlimDetectResult::Unsupported
            };
        }
        if pos + 12 > file_len || !read_exact_ra(read_at, pos, &mut hdr) {
            return SlimDetectResult::Unsupported;
        }
        let len = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]) as u64;
        let chunk_type = &hdr[4..8];
        let payload_start = pos + 8;
        let Some(payload_end) = payload_start.checked_add(len) else {
            return SlimDetectResult::Unsupported;
        };
        let Some(next_pos) = payload_end.checked_add(4) else {
            return SlimDetectResult::Unsupported;
        };
        if next_pos > file_len {
            return SlimDetectResult::Unsupported;
        }
        saw_chunk = true;
        if chunk_type == b"eXIf" {
            if len > MAX_EXIF_PAYLOAD_BYTES as u64 {
                return SlimDetectResult::Unsupported;
            }
            let mut payload = vec![0u8; len as usize];
            if !read_exact_ra(read_at, payload_start, &mut payload) {
                return SlimDetectResult::Unsupported;
            }
            let tiff = if payload.len() > 6 && &payload[0..6] == b"Exif\0\0" {
                &payload[6..]
            } else {
                &payload[..]
            };
            if let Some(sha1) = extract_slim_sha1_from_tiff(tiff) {
                return SlimDetectResult::Found(sha1);
            }
        }
        if chunk_type == b"IEND" {
            return SlimDetectResult::NoneParsed;
        }
        // Intentionally continue past `IDAT`: PNG `eXIf` is valid after `IDAT`!
        pos = next_pos;
    }
    // Exhausted MAX_CONTAINER_CHUNKS without reaching IEND or exact EOF -> allow fallback.
    SlimDetectResult::Unsupported
}

fn scan_webp_exif<F>(file_len: u64, read_at: &F) -> SlimDetectResult
where
    F: Fn(u64, &mut [u8]) -> io::Result<usize>,
{
    let mut pos: u64 = 12;
    let mut hdr = [0u8; 8];
    let mut saw_chunk = false;

    for _ in 0..MAX_CONTAINER_CHUNKS {
        if pos == file_len {
            return if saw_chunk {
                SlimDetectResult::NoneParsed
            } else {
                SlimDetectResult::Unsupported
            };
        }
        if pos + 8 > file_len || !read_exact_ra(read_at, pos, &mut hdr) {
            return SlimDetectResult::Unsupported;
        }
        let chunk_id = &hdr[0..4];
        let len = u32::from_le_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]) as u64;
        let payload_start = pos + 8;
        let Some(payload_end) = payload_start.checked_add(len) else {
            return SlimDetectResult::Unsupported;
        };
        if payload_end > file_len {
            return SlimDetectResult::Unsupported;
        }
        saw_chunk = true;
        if chunk_id == b"EXIF" {
            if len > MAX_EXIF_PAYLOAD_BYTES as u64 {
                return SlimDetectResult::Unsupported;
            }
            let mut payload = vec![0u8; len as usize];
            if !read_exact_ra(read_at, payload_start, &mut payload) {
                return SlimDetectResult::Unsupported;
            }
            let tiff = if payload.len() > 6 && &payload[0..6] == b"Exif\0\0" {
                &payload[6..]
            } else {
                &payload[..]
            };
            if let Some(sha1) = extract_slim_sha1_from_tiff(tiff) {
                return SlimDetectResult::Found(sha1);
            }
        }
        let pad = len & 1;
        let Some(next_pos) = payload_end.checked_add(pad) else {
            return SlimDetectResult::Unsupported;
        };
        if next_pos > file_len {
            if payload_end == file_len {
                return SlimDetectResult::NoneParsed;
            }
            return SlimDetectResult::Unsupported;
        }
        pos = next_pos;
    }
    // Exhausted MAX_CONTAINER_CHUNKS without reaching exact EOF -> allow fallback.
    SlimDetectResult::Unsupported
}

/// Scans ISO Base Media File Format (`ftyp`) containers:
/// - **MP4 / MOV / M4V**: walks top-level boxes (supporting 64-bit `largesize`) to find `moov`
///   even at the tail of multi-GB videos, then inspects `udta`/`meta` for Xiaomi's `MiCloudSHA1`
///   metadata tag embedded in transcoded slim MP4s.
/// - **HEIC / HEIF**: walks `meta` / `mdat` Exif payloads to extract EXIF `UserComment` SHA-1.
///   When a HEIC/HEIF file's `mdat` exceeds `MAX_EXIF_PAYLOAD_BYTES` (where an `iloc`-indexed Exif
///   item may live), returns `Unsupported` so AndroidX `ExifInterface` can inspect `iloc` safely.
fn scan_isobmff<F>(file_len: u64, is_heif_brand: bool, read_at: &F) -> SlimDetectResult
where
    F: Fn(u64, &mut [u8]) -> io::Result<usize>,
{
    let mut pos: u64 = 0;
    let mut hdr = [0u8; 16];
    let mut saw_large_mdat = false;
    let mut saw_meta_box = false;

    for _ in 0..MAX_CONTAINER_CHUNKS {
        if pos + 8 > file_len || !read_exact_ra(read_at, pos, &mut hdr[..8]) {
            break;
        }
        let size32 = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]) as u64;
        let box_type = [hdr[4], hdr[5], hdr[6], hdr[7]];
        let (box_size, header_size) = if size32 == 1 {
            if pos + 16 > file_len || !read_exact_ra(read_at, pos + 8, &mut hdr[8..16]) {
                break;
            }
            let size64 = u64::from_be_bytes([
                hdr[8], hdr[9], hdr[10], hdr[11], hdr[12], hdr[13], hdr[14], hdr[15],
            ]);
            if size64 < 16 {
                break;
            }
            (size64, 16u64)
        } else if size32 == 0 {
            (file_len - pos, 8u64)
        } else if size32 < 8 {
            break;
        } else {
            (size32, 8u64)
        };

        let box_end = match pos.checked_add(box_size) {
            Some(end) if end <= file_len => end,
            _ => break,
        };
        let payload_start = pos + header_size;
        let payload_len = box_end.saturating_sub(payload_start);

        if &box_type == b"moov" {
            if let Some(sha1) = scan_mp4_moov_for_micloud_sha1(payload_start, box_end, read_at) {
                return SlimDetectResult::Found(sha1);
            }
        } else if &box_type == b"meta" {
            saw_meta_box = true;
            let to_read = payload_len.min(MAX_MP4_META_SCAN_BYTES as u64) as usize;
            if to_read > 0 {
                let mut buf = vec![0u8; to_read];
                if read_exact_ra(read_at, payload_start, &mut buf) {
                    if let Some(sha1) = extract_micloud_sha1_from_bytes(&buf) {
                        return SlimDetectResult::Found(sha1);
                    }
                    if let Some(sha1) = scan_embedded_exif_in_bytes(&buf) {
                        return SlimDetectResult::Found(sha1);
                    }
                }
            }
        } else if &box_type == b"udta" {
            if let Some(sha1) = scan_mp4_udta_for_micloud_sha1(payload_start, box_end, read_at) {
                return SlimDetectResult::Found(sha1);
            }
            let to_read = payload_len.min(MAX_MP4_META_SCAN_BYTES as u64) as usize;
            if to_read > 0 {
                let mut buf = vec![0u8; to_read];
                if read_exact_ra(read_at, payload_start, &mut buf) {
                    if let Some(sha1) = scan_embedded_exif_in_bytes(&buf) {
                        return SlimDetectResult::Found(sha1);
                    }
                }
            }
        } else if &box_type == b"mdat" {
            if payload_len <= MAX_EXIF_PAYLOAD_BYTES as u64 {
                // Small HEIC thumbnails sometimes store the Exif item directly in `mdat`.
                let mut buf = vec![0u8; payload_len as usize];
                if read_exact_ra(read_at, payload_start, &mut buf) {
                    if let Some(sha1) = scan_embedded_exif_in_bytes(&buf) {
                        return SlimDetectResult::Found(sha1);
                    }
                }
            } else {
                saw_large_mdat = true;
            }
        }

        pos = box_end;
    }

    if is_heif_brand && (saw_large_mdat || saw_meta_box) {
        return SlimDetectResult::Unsupported;
    }

    SlimDetectResult::NoneParsed
}

fn scan_mp4_moov_for_micloud_sha1<F>(start: u64, end: u64, read_at: &F) -> Option<String>
where
    F: Fn(u64, &mut [u8]) -> io::Result<usize>,
{
    let mut pos = start;
    let mut hdr = [0u8; 16];
    for _ in 0..MAX_CONTAINER_CHUNKS {
        if pos + 8 > end || !read_exact_ra(read_at, pos, &mut hdr[..8]) {
            break;
        }
        let size32 = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]) as u64;
        let box_type = [hdr[4], hdr[5], hdr[6], hdr[7]];
        let (box_size, header_size) = if size32 == 1 {
            if pos + 16 > end || !read_exact_ra(read_at, pos + 8, &mut hdr[8..16]) {
                break;
            }
            let s64 = u64::from_be_bytes([
                hdr[8], hdr[9], hdr[10], hdr[11], hdr[12], hdr[13], hdr[14], hdr[15],
            ]);
            if s64 < 16 {
                break;
            }
            (s64, 16u64)
        } else if size32 == 0 {
            (end - pos, 8u64)
        } else if size32 < 8 {
            break;
        } else {
            (size32, 8u64)
        };
        let box_end = pos.checked_add(box_size)?;
        if box_end > end {
            break;
        }
        let payload_start = pos + header_size;
        let payload_len = box_end.saturating_sub(payload_start);

        if &box_type == b"meta" {
            let to_read = payload_len.min(MAX_MP4_META_SCAN_BYTES as u64) as usize;
            if to_read > 0 {
                let mut buf = vec![0u8; to_read];
                if read_exact_ra(read_at, payload_start, &mut buf) {
                    if let Some(sha1) = extract_micloud_sha1_from_bytes(&buf) {
                        return Some(sha1);
                    }
                }
            }
        } else if &box_type == b"udta" {
            if let Some(sha1) = scan_mp4_udta_for_micloud_sha1(payload_start, box_end, read_at) {
                return Some(sha1);
            }
        }
        pos = box_end;
    }
    None
}

/// Scans an MP4 `udta` container box: first walks structured child `meta` boxes (supporting
/// `moov -> udta -> meta` and top-level `udta -> meta` even when earlier child boxes exist),
/// then falls back to scanning the `udta` raw payload directly.
fn scan_mp4_udta_for_micloud_sha1<F>(start: u64, end: u64, read_at: &F) -> Option<String>
where
    F: Fn(u64, &mut [u8]) -> io::Result<usize>,
{
    let mut pos = start;
    let mut hdr = [0u8; 16];
    for _ in 0..MAX_CONTAINER_CHUNKS {
        if pos + 8 > end || !read_exact_ra(read_at, pos, &mut hdr[..8]) {
            break;
        }
        let size32 = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]) as u64;
        let box_type = [hdr[4], hdr[5], hdr[6], hdr[7]];
        let (box_size, header_size) = if size32 == 1 {
            if pos + 16 > end || !read_exact_ra(read_at, pos + 8, &mut hdr[8..16]) {
                break;
            }
            let s64 = u64::from_be_bytes([
                hdr[8], hdr[9], hdr[10], hdr[11], hdr[12], hdr[13], hdr[14], hdr[15],
            ]);
            if s64 < 16 {
                break;
            }
            (s64, 16u64)
        } else if size32 == 0 {
            (end - pos, 8u64)
        } else if size32 < 8 {
            break;
        } else {
            (size32, 8u64)
        };
        let box_end = match pos.checked_add(box_size) {
            Some(e) if e <= end => e,
            _ => break,
        };
        let payload_start = pos + header_size;
        let payload_len = box_end.saturating_sub(payload_start);

        if &box_type == b"meta" {
            let to_read = payload_len.min(MAX_MP4_META_SCAN_BYTES as u64) as usize;
            if to_read > 0 {
                let mut buf = vec![0u8; to_read];
                if read_exact_ra(read_at, payload_start, &mut buf) {
                    if let Some(sha1) = extract_micloud_sha1_from_bytes(&buf) {
                        return Some(sha1);
                    }
                }
            }
        }
        pos = box_end;
    }

    let raw_len = end.saturating_sub(start).min(MAX_MP4_META_SCAN_BYTES as u64) as usize;
    if raw_len > 0 {
        let mut buf = vec![0u8; raw_len];
        if read_exact_ra(read_at, start, &mut buf) {
            if let Some(sha1) = extract_micloud_sha1_from_bytes(&buf) {
                return Some(sha1);
            }
        }
    }
    None
}

const MICLOUD_MP4_KEYS: &[&[u8]] = &[b"com.xiaomi.micloud.sha1", b"MiCloudSHA1"];

/// Parses a structured QuickTime `keys` box (`[4 size]["keys"][4 ver/flags][4 entry_count][entries...]`).
/// Returns `(has_valid_keys_box, matched_1_based_index)` so callers never fall through to an unscoped
/// `ilst` scan when a valid structured `keys` table exists without any Xiaomi MiCloud SHA-1 key.
fn find_quicktime_key_index(buf: &[u8], target_key: &[u8]) -> (bool, Option<u32>) {
    let mut found_valid_keys_box = false;
    let mut search = 0usize;
    while let Some(rel) = find_subslice(&buf[search..], b"keys") {
        let tag_pos = search + rel;
        if tag_pos >= 4 && tag_pos + 12 <= buf.len() {
            let box_size = u32::from_be_bytes([
                buf[tag_pos - 4],
                buf[tag_pos - 3],
                buf[tag_pos - 2],
                buf[tag_pos - 1],
            ]) as usize;
            if let Some(box_end) = (tag_pos - 4).checked_add(box_size) {
                if box_size >= 16 && box_end <= buf.len() {
                    let entry_count = u32::from_be_bytes([
                        buf[tag_pos + 8],
                        buf[tag_pos + 9],
                        buf[tag_pos + 10],
                        buf[tag_pos + 11],
                    ]);
                    if entry_count > 0 && entry_count <= 4096 {
                        found_valid_keys_box = true;
                        let mut cur = tag_pos + 12;
                        for idx in 1..=entry_count {
                            if cur + 8 > box_end {
                                break;
                            }
                            let key_size = u32::from_be_bytes([
                                buf[cur],
                                buf[cur + 1],
                                buf[cur + 2],
                                buf[cur + 3],
                            ]) as usize;
                            let Some(next_cur) = cur.checked_add(key_size) else {
                                break;
                            };
                            if key_size < 8 || next_cur > box_end {
                                break;
                            }
                            // Entry layout: [4 key_size][4 namespace (e.g. "mdta")][key_name...]
                            let mut key_name = &buf[cur + 8..next_cur];
                            while let Some(stripped) = key_name.strip_suffix(b"\0") {
                                key_name = stripped;
                            }
                            let is_reverse_dns_match = key_name.len() > target_key.len()
                                && key_name.ends_with(target_key)
                                && key_name[key_name.len() - target_key.len() - 1] == b'.';
                            if key_name == target_key || is_reverse_dns_match {
                                return (true, Some(idx));
                            }
                            cur = next_cur;
                        }
                    }
                }
            }
        }
        search = tag_pos + 4;
    }
    (found_valid_keys_box, None)
}

fn scan_structured_ilst_for_key_index(buf: &[u8], wanted_idx: u32) -> Option<String> {
    let mut search = 0usize;
    while let Some(rel) = find_subslice(&buf[search..], b"ilst") {
        let ilst_pos = search + rel;
        if ilst_pos >= 4 {
            let ilst_size = u32::from_be_bytes([
                buf[ilst_pos - 4],
                buf[ilst_pos - 3],
                buf[ilst_pos - 2],
                buf[ilst_pos - 1],
            ]) as usize;
            if ilst_size >= 8 {
                let ilst_end = (ilst_pos - 4)
                    .checked_add(ilst_size)
                    .map(|e| e.min(buf.len()))
                    .unwrap_or(buf.len());
                let mut cur = ilst_pos + 4;
                let mut walked = 0usize;
                while cur + 8 <= ilst_end && walked < 4096 {
                    walked += 1;
                    let item_size = u32::from_be_bytes([
                        buf[cur],
                        buf[cur + 1],
                        buf[cur + 2],
                        buf[cur + 3],
                    ]) as usize;
                    let item_key_idx = u32::from_be_bytes([
                        buf[cur + 4],
                        buf[cur + 5],
                        buf[cur + 6],
                        buf[cur + 7],
                    ]);
                    let Some(item_end) = cur.checked_add(item_size) else {
                        break;
                    };
                    if item_size < 8 || item_end > ilst_end {
                        break;
                    }
                    if item_key_idx == wanted_idx {
                        if let Some(sha1) = scan_ilst_data_atoms(&buf[cur + 8..item_end]) {
                            return Some(sha1);
                        }
                    }
                    cur = item_end;
                }
            }
        }
        search = ilst_pos + 4;
    }
    None
}

/// Extracts Xiaomi's `com.xiaomi.micloud.sha1` or `MiCloudSHA1` metadata value from MP4 `udta`/`meta` bytes.
/// Handles structured QuickTime `keys` + `ilst` (binding key index -> matching `ilst` item atom -> `data`),
/// inline key + 40-char hex SHA-1, and flat `ilst` `data` fallback when no structured `keys` box exists.
pub fn extract_micloud_sha1_from_bytes(buf: &[u8]) -> Option<String> {
    let (matched_key, key_pos) = MICLOUD_MP4_KEYS
        .iter()
        .find_map(|&needle| find_subslice(buf, needle).map(|pos| (needle, pos)))?;

    // Check structured QuickTime `keys` box across all candidate keys first.
    let mut has_valid_keys_box = false;
    let mut matched_indices: Vec<u32> = Vec::new();
    for &candidate in MICLOUD_MP4_KEYS {
        let (valid_keys_box, idx_opt) = find_quicktime_key_index(buf, candidate);
        if valid_keys_box {
            has_valid_keys_box = true;
        }
        if let Some(idx) = idx_opt {
            if !matched_indices.contains(&idx) {
                matched_indices.push(idx);
            }
        }
    }

    // 1. Structured QuickTime `meta` (`keys` index -> matching `ilst` item box -> `data` atom).
    if let Some(ilst_pos) = find_subslice(buf, b"ilst") {
        if has_valid_keys_box {
            // If a valid structured QuickTime `keys` box existed without any matching candidate key,
            // NEVER fall through to unscoped `ilst` data scanning (could bind an unrelated 40-hex tag).
            if matched_indices.is_empty() {
                return None;
            }
            for wanted_idx in matched_indices {
                if let Some(sha1) = scan_structured_ilst_for_key_index(buf, wanted_idx) {
                    return Some(sha1);
                }
            }
            return None;
        }

        // 2. Fallback for unstructured/single-entry `ilst` layouts where `keys` wasn't a full QuickTime box.
        let ilst_limit = ilst_pos.saturating_add(64 * 1024).min(buf.len());
        let ilst_slice = &buf[ilst_pos..ilst_limit];
        if let Some(sha1) = scan_ilst_data_atoms(ilst_slice) {
            return Some(sha1);
        }
    }

    // If a valid structured `keys` box exists without a matching `ilst` binding, do not guess inline bytes.
    if has_valid_keys_box {
        return None;
    }

    // 3. Inline nearby bytes immediately after the matched key (key=value or key\0value).
    let after = &buf[key_pos + matched_key.len()..];
    let near_end = after.len().min(256);
    if let Some(sha1) = find_40_hex_sha1_in_bytes(&after[..near_end]) {
        return Some(sha1);
    }

    None
}

fn scan_ilst_data_atoms(slice: &[u8]) -> Option<String> {
    let mut cursor = 0usize;
    while let Some(rel) = find_subslice(&slice[cursor..], b"data") {
        let data_hdr = cursor + rel;
        if data_hdr >= 4 && data_hdr + 12 <= slice.len() {
            let atom_start = data_hdr - 4;
            let atom_len = u32::from_be_bytes([
                slice[atom_start],
                slice[atom_start + 1],
                slice[atom_start + 2],
                slice[atom_start + 3],
            ]) as usize;
            // `data` atom layout: [4 size][4 "data"][4 type][4 locale][payload...]
            if atom_len >= 16 + 40 {
                if let Some(atom_end) = atom_start.checked_add(atom_len) {
                    if atom_end <= slice.len() {
                        let val_bytes = &slice[data_hdr + 12..atom_end];
                        if let Ok(val_str) = std::str::from_utf8(val_bytes) {
                            let bare = val_str.replace('\0', "").trim().to_ascii_lowercase();
                            if is_valid_sha1(&bare) {
                                return Some(bare);
                            }
                            if let Some(sha1) = parse_xiaomi_slim_sha1(val_str) {
                                return Some(sha1);
                            }
                        }
                    }
                }
            }
        }
        cursor = data_hdr + 4;
    }
    None
}

fn scan_embedded_exif_in_bytes(buf: &[u8]) -> Option<String> {
    let mut offset = 0usize;
    while let Some(rel) = find_subslice(&buf[offset..], b"Exif\0\0") {
        let tiff_start = offset + rel + 6;
        if tiff_start + 8 <= buf.len() {
            if let Some(sha1) = extract_slim_sha1_from_tiff(&buf[tiff_start..]) {
                return Some(sha1);
            }
        }
        offset = tiff_start;
    }
    None
}

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || needle.len() > haystack.len() {
        return None;
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn find_40_hex_sha1_in_bytes(bytes: &[u8]) -> Option<String> {
    let mut run_start: Option<usize> = None;
    for (i, &b) in bytes.iter().enumerate() {
        if b.is_ascii_hexdigit() {
            if run_start.is_none() {
                run_start = Some(i);
            }
        } else if let Some(s) = run_start.take() {
            if i - s == 40 {
                if let Ok(str_val) = std::str::from_utf8(&bytes[s..i]) {
                    let lower = str_val.to_ascii_lowercase();
                    if is_valid_sha1(&lower) {
                        return Some(lower);
                    }
                }
            }
        }
    }
    if let Some(s) = run_start {
        if bytes.len() - s == 40 {
            if let Ok(str_val) = std::str::from_utf8(&bytes[s..]) {
                let lower = str_val.to_ascii_lowercase();
                if is_valid_sha1(&lower) {
                    return Some(lower);
                }
            }
        }
    }
    None
}

fn read_u16(buf: &[u8], off: usize, le: bool) -> Option<u16> {
    let end = off.checked_add(2)?;
    let b: [u8; 2] = buf.get(off..end)?.try_into().ok()?;
    Some(if le {
        u16::from_le_bytes(b)
    } else {
        u16::from_be_bytes(b)
    })
}

fn read_u32(buf: &[u8], off: usize, le: bool) -> Option<u32> {
    let end = off.checked_add(4)?;
    let b: [u8; 4] = buf.get(off..end)?.try_into().ok()?;
    Some(if le {
        u32::from_le_bytes(b)
    } else {
        u32::from_be_bytes(b)
    })
}

fn extract_slim_sha1_from_tiff(tiff: &[u8]) -> Option<String> {
    if tiff.len() < 8 {
        return None;
    }
    let le = match &tiff[0..2] {
        b"II" => true,
        b"MM" => false,
        _ => return None,
    };
    if read_u16(tiff, 2, le)? != 42 {
        return None;
    }
    let ifd0_off = read_u32(tiff, 4, le)? as usize;
    // Primary: ExifIFD (0x8769) -> UserComment (0x9286)
    if let Some(exif_ifd_off) = find_ifd_pointer_tag(tiff, ifd0_off, le, TAG_EXIF_IFD_POINTER) {
        if let Some(raw) = find_ifd_bytes_tag(tiff, exif_ifd_off as usize, le, TAG_USER_COMMENT) {
            if let Some(sha1) = parse_user_comment_raw_bytes(raw, le) {
                return Some(sha1);
            }
        }
    }
    // Secondary fallback: UserComment stored directly in IFD0
    if let Some(raw) = find_ifd_bytes_tag(tiff, ifd0_off, le, TAG_USER_COMMENT) {
        if let Some(sha1) = parse_user_comment_raw_bytes(raw, le) {
            return Some(sha1);
        }
    }
    None
}

fn find_ifd_pointer_tag(tiff: &[u8], ifd_off: usize, le: bool, wanted_tag: u16) -> Option<u32> {
    let count = read_u16(tiff, ifd_off, le)? as usize;
    let entries_start = ifd_off.checked_add(2)?;
    for i in 0..count {
        let entry = entries_start.checked_add(i.checked_mul(12)?)?;
        if entry.checked_add(12)? > tiff.len() {
            break;
        }
        let tag = read_u16(tiff, entry, le)?;
        if tag == wanted_tag {
            let field_type = read_u16(tiff, entry + 2, le)?;
            return if field_type == 3 {
                // TIFF SHORT (2 bytes), stored in first 2 bytes of value/offset field
                read_u16(tiff, entry + 8, le).map(u32::from)
            } else {
                // TIFF LONG / IFD (4 bytes)
                read_u32(tiff, entry + 8, le)
            };
        }
    }
    None
}

fn tiff_type_width(field_type: u16) -> usize {
    match field_type {
        1 | 2 | 6 | 7 => 1,
        3 | 8 => 2,
        4 | 9 | 11 => 4,
        5 | 10 | 12 => 8,
        _ => 1,
    }
}

fn find_ifd_bytes_tag<'a>(
    tiff: &'a [u8],
    ifd_off: usize,
    le: bool,
    wanted_tag: u16,
) -> Option<&'a [u8]> {
    let count = read_u16(tiff, ifd_off, le)? as usize;
    let entries_start = ifd_off.checked_add(2)?;
    for i in 0..count {
        let entry = entries_start.checked_add(i.checked_mul(12)?)?;
        if entry.checked_add(12)? > tiff.len() {
            break;
        }
        let tag = read_u16(tiff, entry, le)?;
        if tag == wanted_tag {
            let field_type = read_u16(tiff, entry + 2, le)?;
            let value_count = read_u32(tiff, entry + 4, le)? as usize;
            let byte_len = value_count.checked_mul(tiff_type_width(field_type))?;
            if byte_len == 0 || byte_len > MAX_EXIF_PAYLOAD_BYTES {
                return None;
            }
            return if byte_len <= 4 {
                tiff.get(entry + 8..entry + 8 + byte_len)
            } else {
                let value_off = read_u32(tiff, entry + 8, le)? as usize;
                let value_end = value_off.checked_add(byte_len)?;
                tiff.get(value_off..value_end)
            };
        }
    }
    None
}

fn decode_utf16_bytes(body: &[u8], le: bool) -> Option<String> {
    if body.len() < 2 || body.len() % 2 != 0 {
        return None;
    }
    let units: Vec<u16> = body
        .chunks_exact(2)
        .map(|c| {
            if le {
                u16::from_le_bytes([c[0], c[1]])
            } else {
                u16::from_be_bytes([c[0], c[1]])
            }
        })
        .collect();
    String::from_utf16(&units).ok()
}

/// Decodes EXIF `UserComment` bytes across ASCII, UTF-16LE, UTF-16BE (Android/Xiaomi "MM" TIFF),
/// and raw UTF-8/zero-prefixed payloads, returning the validated 40-char Xiaomi slim SHA-1 if present.
fn parse_user_comment_raw_bytes(raw: &[u8], tiff_le: bool) -> Option<String> {
    if raw.len() >= 8 {
        if &raw[0..5] == b"ASCII" {
            let s = String::from_utf8_lossy(&raw[8..]);
            if let Some(sha1) = parse_xiaomi_slim_sha1(&s) {
                return Some(sha1);
            }
        }
        if &raw[0..7] == b"UNICODE" {
            let body = &raw[8..];
            // Check BOM first if present, then TIFF endianness, then opposite endianness, then UTF-8
            let (stripped, bom_le) = if body.len() >= 2 && body[0] == 0xFF && body[1] == 0xFE {
                (&body[2..], Some(true))
            } else if body.len() >= 2 && body[0] == 0xFE && body[1] == 0xFF {
                (&body[2..], Some(false))
            } else {
                (body, None)
            };
            let primary_le = bom_le.unwrap_or(tiff_le);
            if let Some(s) = decode_utf16_bytes(stripped, primary_le) {
                if let Some(sha1) = parse_xiaomi_slim_sha1(&s) {
                    return Some(sha1);
                }
            }
            if let Some(s) = decode_utf16_bytes(stripped, !primary_le) {
                if let Some(sha1) = parse_xiaomi_slim_sha1(&s) {
                    return Some(sha1);
                }
            }
            let utf8_fallback = String::from_utf8_lossy(body);
            if let Some(sha1) = parse_xiaomi_slim_sha1(&utf8_fallback) {
                return Some(sha1);
            }
        }
    }
    let raw_str = String::from_utf8_lossy(raw);
    parse_xiaomi_slim_sha1(&raw_str)
}

/// Fast pure-Rust Motion Photo XMP scanner (Google/Xiaomi GCamera v1 + Container v2).
/// Operates strictly on raw byte slices `&[u8]` — immune to UTF-8 char-boundary panics!
pub fn parse_motion_photo_xmp(header_bytes: &[u8], total_file_size: u64) -> Option<u64> {
    if find_subslice(header_bytes, b"MicroVideo").is_none()
        && find_subslice(header_bytes, b"MotionPhoto").is_none()
    {
        return None;
    }
    // v1: GCamera:MicroVideoOffset="142857"
    if let Some(val) = extract_xml_attr_bytes(header_bytes, b"MicroVideoOffset") {
        if let Ok(offset) = val.parse::<u64>() {
            if offset > 0 && offset < total_file_size {
                return Some(offset);
            }
        }
    }
    // v2: Item:Mime="video/mp4" ... Item:Length="256000"
    if let Some(mp4_pos) = find_subslice(header_bytes, b"video/mp4") {
        let window_start = mp4_pos.saturating_sub(120);
        let window_end = (mp4_pos + 240).min(header_bytes.len());
        let window = &header_bytes[window_start..window_end];
        if let Some(val) = extract_xml_attr_bytes(window, b"Length") {
            if let Ok(len) = val.parse::<u64>() {
                if len > 0 && len < total_file_size {
                    return Some(len);
                }
            }
        }
    }
    None
}

fn extract_xml_attr_bytes<'a>(haystack: &'a [u8], attr_suffix: &[u8]) -> Option<&'a str> {
    let mut needle = Vec::with_capacity(attr_suffix.len() + 2);
    needle.extend_from_slice(attr_suffix);
    needle.extend_from_slice(b"=\"");
    let start = find_subslice(haystack, &needle)? + needle.len();
    let rest = &haystack[start..];
    let end = rest.iter().position(|&b| b == b'"')?;
    std::str::from_utf8(&rest[..end]).ok()
}

pub fn detect_motion_photo_offset_path<P: AsRef<Path>>(path: P) -> io::Result<Option<u64>> {
    use std::io::Read;
    let meta = std::fs::metadata(&path)?;
    let total = meta.len();
    let mut buf = Vec::with_capacity(64 * 1024);
    File::open(&path)?
        .take(MAX_XMP_SCAN_BYTES as u64)
        .read_to_end(&mut buf)?;
    Ok(parse_motion_photo_xmp(&buf, total))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn build_minimal_tiff_with_comment(comment_bytes: &[u8]) -> Vec<u8> {
        let mut tiff = Vec::new();
        tiff.extend_from_slice(b"II");
        tiff.extend_from_slice(&42u16.to_le_bytes());
        tiff.extend_from_slice(&8u32.to_le_bytes()); // IFD0 offset = 8
        // IFD0: 1 entry (ExifIFDPointer -> offset 26)
        tiff.extend_from_slice(&1u16.to_le_bytes());
        tiff.extend_from_slice(&TAG_EXIF_IFD_POINTER.to_le_bytes());
        tiff.extend_from_slice(&4u16.to_le_bytes()); // LONG
        tiff.extend_from_slice(&1u32.to_le_bytes());
        tiff.extend_from_slice(&26u32.to_le_bytes());
        tiff.extend_from_slice(&0u32.to_le_bytes());
        // Exif IFD at offset 26: 1 entry (UserComment -> offset 44)
        tiff.extend_from_slice(&1u16.to_le_bytes());
        tiff.extend_from_slice(&TAG_USER_COMMENT.to_le_bytes());
        tiff.extend_from_slice(&7u16.to_le_bytes()); // UNDEFINED
        tiff.extend_from_slice(&(comment_bytes.len() as u32).to_le_bytes());
        tiff.extend_from_slice(&44u32.to_le_bytes());
        tiff.extend_from_slice(&0u32.to_le_bytes());
        tiff.extend_from_slice(comment_bytes);
        tiff
    }

    #[test]
    fn parses_raw_and_unpadded_base64_xiaomi_user_comment() {
        let sha = "0123456789abcdef0123456789abcdef01234567";
        let raw = format!(r#"{{"ext":"jpg","sha1":"{sha}"}}"#);
        assert_eq!(parse_xiaomi_slim_sha1(&raw).as_deref(), Some(sha));

        let unpadded = base64::engine::general_purpose::STANDARD_NO_PAD.encode(raw.as_bytes());
        assert_eq!(parse_xiaomi_slim_sha1(&unpadded).as_deref(), Some(sha));
    }

    #[test]
    fn detects_jpeg_exif_user_comment_and_returns_none_parsed_for_normal_jpeg() {
        let sha = "fedcba9876543210fedcba9876543210fedcba98";
        let comment = format!("ASCII\0\0\0{{\"ext\":\"jpg\",\"sha1\":\"{sha}\"}}");
        let tiff = build_minimal_tiff_with_comment(comment.as_bytes());

        let mut app1 = Vec::new();
        app1.extend_from_slice(b"Exif\0\0");
        app1.extend_from_slice(&tiff);

        let mut jpeg = vec![0xFF, 0xD8, 0xFF, 0xE1];
        jpeg.extend_from_slice(&((app1.len() + 2) as u16).to_be_bytes());
        jpeg.extend_from_slice(&app1);
        jpeg.extend_from_slice(&[0xFF, 0xD9]);

        assert_eq!(detect_slim_sha1_slice(&jpeg), SlimDetectResult::Found(sha.to_string()));

        let normal_jpeg = vec![
            0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x06, b'J', b'F', b'I', b'F', 0xFF, 0xDA, 0x00, 0x02,
            0xFF, 0xD9,
        ];
        assert_eq!(detect_slim_sha1_slice(&normal_jpeg), SlimDetectResult::NoneParsed);
    }

    #[test]
    fn detects_png_exif_after_idat() {
        let sha = "11223344556677889900aabbccddeeff00112233";
        let comment = format!("ASCII\0\0\0{{\"ext\":\"png\",\"sha1\":\"{sha}\"}}");
        let tiff = build_minimal_tiff_with_comment(comment.as_bytes());

        let mut png = Vec::new();
        png.extend_from_slice(b"\x89PNG\r\n\x1a\n");
        // IDAT chunk first
        png.extend_from_slice(&4u32.to_be_bytes());
        png.extend_from_slice(b"IDAT");
        png.extend_from_slice(&[1, 2, 3, 4]);
        png.extend_from_slice(&[0, 0, 0, 0]);
        // eXIf chunk AFTER IDAT
        png.extend_from_slice(&(tiff.len() as u32).to_be_bytes());
        png.extend_from_slice(b"eXIf");
        png.extend_from_slice(&tiff);
        png.extend_from_slice(&[0, 0, 0, 0]);
        // IEND
        png.extend_from_slice(&0u32.to_be_bytes());
        png.extend_from_slice(b"IEND");
        png.extend_from_slice(&[0, 0, 0, 0]);

        assert_eq!(detect_slim_sha1_slice(&png), SlimDetectResult::Found(sha.to_string()));
    }

    #[test]
    fn detects_webp_exif_beyond_256kib() {
        let sha = "abcdef0123456789abcdef0123456789abcdef01";
        let comment = format!("ASCII\0\0\0{{\"ext\":\"webp\",\"sha1\":\"{sha}\"}}");
        let tiff = build_minimal_tiff_with_comment(comment.as_bytes());

        let vp8_len = 300 * 1024usize;
        let mut webp = Vec::new();
        webp.extend_from_slice(b"RIFF");
        let riff_size = (4 + 8 + vp8_len + 8 + tiff.len()) as u32;
        webp.extend_from_slice(&riff_size.to_le_bytes());
        webp.extend_from_slice(b"WEBP");
        webp.extend_from_slice(b"VP8 ");
        webp.extend_from_slice(&(vp8_len as u32).to_le_bytes());
        webp.resize(webp.len() + vp8_len, 0);
        webp.extend_from_slice(b"EXIF");
        webp.extend_from_slice(&(tiff.len() as u32).to_le_bytes());
        webp.extend_from_slice(&tiff);

        assert_eq!(detect_slim_sha1_slice(&webp), SlimDetectResult::Found(sha.to_string()));
    }

    #[test]
    fn detects_mp4_micloud_sha1_in_tail_moov() {
        let sha = "aabbccddeeff00112233445566778899aabbccdd";
        // Build MP4: [ftyp][mdat 400KB][moov -> meta(keys + ilst(data -> sha))]
        let mut mp4 = Vec::new();
        // ftyp (16 bytes)
        mp4.extend_from_slice(&16u32.to_be_bytes());
        mp4.extend_from_slice(b"ftypisom");
        mp4.extend_from_slice(&0u32.to_be_bytes());
        // mdat (300KB)
        let mdat_payload = 300 * 1024usize;
        mp4.extend_from_slice(&((8 + mdat_payload) as u32).to_be_bytes());
        mp4.extend_from_slice(b"mdat");
        mp4.resize(mp4.len() + mdat_payload, 0x55);

        // meta box containing keys ("MiCloudSHA1") + ilst -> data
        let mut data_atom = Vec::new();
        let data_len = (16 + sha.len()) as u32;
        data_atom.extend_from_slice(&data_len.to_be_bytes());
        data_atom.extend_from_slice(b"data");
        data_atom.extend_from_slice(&1u32.to_be_bytes()); // UTF-8 type
        data_atom.extend_from_slice(&0u32.to_be_bytes()); // locale
        data_atom.extend_from_slice(sha.as_bytes());

        let mut ilst_box = Vec::new();
        ilst_box.extend_from_slice(&((8 + data_atom.len()) as u32).to_be_bytes());
        ilst_box.extend_from_slice(b"ilst");
        ilst_box.extend_from_slice(&data_atom);

        let mut meta_payload = Vec::new();
        meta_payload.extend_from_slice(&[0u8; 4]); // version/flags
        meta_payload.extend_from_slice(b"keysMiCloudSHA1");
        meta_payload.extend_from_slice(&ilst_box);

        let mut meta_box = Vec::new();
        meta_box.extend_from_slice(&((8 + meta_payload.len()) as u32).to_be_bytes());
        meta_box.extend_from_slice(b"meta");
        meta_box.extend_from_slice(&meta_payload);

        let mut moov_box = Vec::new();
        moov_box.extend_from_slice(&((8 + meta_box.len()) as u32).to_be_bytes());
        moov_box.extend_from_slice(b"moov");
        moov_box.extend_from_slice(&meta_box);
        mp4.extend_from_slice(&moov_box);

        assert_eq!(detect_slim_sha1_slice(&mp4), SlimDetectResult::Found(sha.to_string()));
    }

    #[test]
    fn motion_photo_xmp_never_panics_on_binary_bytes() {
        let mut raw = vec![0xFFu8, 0xFE, 0x80, 0xC3, 0x28];
        raw.extend_from_slice(
            br#"<x:xmpmeta><rdf:Description GCamera:MotionPhoto="1"><Item:Mime="video/mp4" Item:Length="512000"/></rdf:Description></x:xmpmeta>"#,
        );
        raw.extend_from_slice(&[0xFF, 0xAA, 0x80, 0x80, 0x99]);
        assert_eq!(parse_motion_photo_xmp(&raw, 4_000_000), Some(512_000));
    }

    #[test]
    fn detects_big_endian_mm_tiff_unicode_utf16be_and_jpeg_com_user_comment() {
        let sha = "49c4741b61c1cc2e82090ffd4e8f196a693d759a";
        let json = format!(r#"{{"ext":"jpg","sha1":"{sha}"}}"#);
        let mut unicode_be = b"UNICODE\0".to_vec();
        for unit in json.encode_utf16() {
            unicode_be.extend_from_slice(&unit.to_be_bytes());
        }

        // Big-Endian ("MM") TIFF matching AndroidX / Xiaomi ExifInterface output
        let mut tiff = Vec::new();
        tiff.extend_from_slice(b"MM");
        tiff.extend_from_slice(&42u16.to_be_bytes());
        tiff.extend_from_slice(&8u32.to_be_bytes());
        tiff.extend_from_slice(&1u16.to_be_bytes());
        tiff.extend_from_slice(&TAG_EXIF_IFD_POINTER.to_be_bytes());
        tiff.extend_from_slice(&4u16.to_be_bytes());
        tiff.extend_from_slice(&1u32.to_be_bytes());
        tiff.extend_from_slice(&26u32.to_be_bytes());
        tiff.extend_from_slice(&0u32.to_be_bytes());
        tiff.extend_from_slice(&1u16.to_be_bytes());
        tiff.extend_from_slice(&TAG_USER_COMMENT.to_be_bytes());
        tiff.extend_from_slice(&7u16.to_be_bytes());
        tiff.extend_from_slice(&(unicode_be.len() as u32).to_be_bytes());
        tiff.extend_from_slice(&44u32.to_be_bytes());
        tiff.extend_from_slice(&0u32.to_be_bytes());
        tiff.extend_from_slice(&unicode_be);

        let mut app1 = b"Exif\0\0".to_vec();
        app1.extend_from_slice(&tiff);
        let mut jpeg_be = vec![0xFF, 0xD8, 0xFF, 0xE1];
        jpeg_be.extend_from_slice(&((app1.len() + 2) as u16).to_be_bytes());
        jpeg_be.extend_from_slice(&app1);
        jpeg_be.extend_from_slice(&[0xFF, 0xD9]);
        assert_eq!(detect_slim_sha1_slice(&jpeg_be), SlimDetectResult::Found(sha.to_string()));

        // JPEG COM (0xFE) comment segment fallback
        let mut jpeg_com = vec![0xFF, 0xD8, 0xFF, 0xFE];
        jpeg_com.extend_from_slice(&((json.len() + 2) as u16).to_be_bytes());
        jpeg_com.extend_from_slice(json.as_bytes());
        jpeg_com.extend_from_slice(&[0xFF, 0xD9]);
        assert_eq!(detect_slim_sha1_slice(&jpeg_com), SlimDetectResult::Found(sha.to_string()));
    }

    #[test]
    fn heic_with_large_mdat_returns_unsupported_for_java_exif_fallback() {
        let mut heic = Vec::new();
        heic.extend_from_slice(&16u32.to_be_bytes());
        heic.extend_from_slice(b"ftypheic");
        heic.extend_from_slice(&0u32.to_be_bytes());
        // mdat > 512 KiB (simulated via virtual random-access reader without allocating huge RAM)
        let large_mdat_size: u64 = 1024 * 1024;
        heic.extend_from_slice(&((8 + large_mdat_size) as u32).to_be_bytes());
        heic.extend_from_slice(b"mdat");
        let total_len = 16 + 8 + large_mdat_size;
        let read_at = |off: u64, buf: &mut [u8]| -> io::Result<usize> {
            let start = off as usize;
            if start < heic.len() {
                let n = buf.len().min(heic.len() - start);
                buf[..n].copy_from_slice(&heic[start..start + n]);
                Ok(n)
            } else if off < total_len {
                let rem = (total_len - off).min(buf.len() as u64) as usize;
                buf[..rem].fill(0);
                Ok(rem)
            } else {
                Ok(0)
            }
        };
        assert_eq!(
            detect_slim_sha1_random_access(total_len, &read_at),
            SlimDetectResult::Unsupported
        );
    }

    #[test]
    fn quicktime_keys_ilst_binds_correct_index_and_handles_malformed_atom_len() {
        let wrong_sha = "1111111111111111111111111111111111111111";
        let right_sha = "2222222222222222222222222222222222222222";

        // Build structured `keys` box: key 1 = "com.other.hash", key 2 = "MiCloudSHA1"
        let mut keys_entries = Vec::new();
        let k1 = b"com.other.hash";
        keys_entries.extend_from_slice(&((8 + k1.len()) as u32).to_be_bytes());
        keys_entries.extend_from_slice(b"mdta");
        keys_entries.extend_from_slice(k1);
        let k2 = b"MiCloudSHA1";
        keys_entries.extend_from_slice(&((8 + k2.len()) as u32).to_be_bytes());
        keys_entries.extend_from_slice(b"mdta");
        keys_entries.extend_from_slice(k2);

        let mut keys_box = Vec::new();
        keys_box.extend_from_slice(&((16 + keys_entries.len()) as u32).to_be_bytes());
        keys_box.extend_from_slice(b"keys");
        keys_box.extend_from_slice(&0u32.to_be_bytes()); // ver/flags
        keys_box.extend_from_slice(&2u32.to_be_bytes()); // entry_count = 2
        keys_box.extend_from_slice(&keys_entries);

        let build_ilst_item = |idx: u32, val: &str| -> Vec<u8> {
            let mut data = Vec::new();
            data.extend_from_slice(&((16 + val.len()) as u32).to_be_bytes());
            data.extend_from_slice(b"data");
            data.extend_from_slice(&1u32.to_be_bytes());
            data.extend_from_slice(&0u32.to_be_bytes());
            data.extend_from_slice(val.as_bytes());
            let mut item = Vec::new();
            item.extend_from_slice(&((8 + data.len()) as u32).to_be_bytes());
            item.extend_from_slice(&idx.to_be_bytes());
            item.extend_from_slice(&data);
            item
        };

        let item1 = build_ilst_item(1, wrong_sha);
        let item2 = build_ilst_item(2, right_sha);
        let mut ilst_box = Vec::new();
        ilst_box.extend_from_slice(&((8 + item1.len() + item2.len()) as u32).to_be_bytes());
        ilst_box.extend_from_slice(b"ilst");
        ilst_box.extend_from_slice(&item1);
        ilst_box.extend_from_slice(&item2);

        let mut meta = Vec::new();
        meta.extend_from_slice(&keys_box);
        meta.extend_from_slice(&ilst_box);
        assert_eq!(extract_micloud_sha1_from_bytes(&meta).as_deref(), Some(right_sha));

        // Malformed huge atom_len (0xFFFF_FFFF) must NOT panic with overflow
        let mut corrupt = b"keysMiCloudSHA1ilst".to_vec();
        corrupt.extend_from_slice(&u32::MAX.to_be_bytes());
        corrupt.extend_from_slice(b"data00000000");
        corrupt.extend_from_slice(right_sha.as_bytes());
        assert_eq!(extract_micloud_sha1_from_bytes(&corrupt), None);
    }

    fn build_tiff_with_typed_comment(comment_bytes: &[u8], field_type: u16, le: bool) -> Vec<u8> {
        let mut tiff = Vec::new();
        let put_u16 = |v: &mut Vec<u8>, x: u16| {
            if le {
                v.extend_from_slice(&x.to_le_bytes());
            } else {
                v.extend_from_slice(&x.to_be_bytes());
            }
        };
        let put_u32 = |v: &mut Vec<u8>, x: u32| {
            if le {
                v.extend_from_slice(&x.to_le_bytes());
            } else {
                v.extend_from_slice(&x.to_be_bytes());
            }
        };

        tiff.extend_from_slice(if le { b"II" } else { b"MM" });
        put_u16(&mut tiff, 42);
        put_u32(&mut tiff, 8); // IFD0 offset
        // IFD0: 1 entry (ExifIFDPointer -> 26)
        put_u16(&mut tiff, 1);
        put_u16(&mut tiff, TAG_EXIF_IFD_POINTER);
        put_u16(&mut tiff, 4); // LONG
        put_u32(&mut tiff, 1);
        put_u32(&mut tiff, 26);
        put_u32(&mut tiff, 0);
        // ExifIFD at 26: 1 entry (UserComment -> 44)
        put_u16(&mut tiff, 1);
        put_u16(&mut tiff, TAG_USER_COMMENT);
        put_u16(&mut tiff, field_type);
        put_u32(&mut tiff, comment_bytes.len() as u32);
        put_u32(&mut tiff, 44);
        put_u32(&mut tiff, 0);
        tiff.extend_from_slice(comment_bytes);
        tiff
    }

    fn wrap_tiff_in_jpeg(tiff: &[u8]) -> Vec<u8> {
        let mut app1 = b"Exif\0\0".to_vec();
        app1.extend_from_slice(tiff);
        let mut jpeg = vec![0xFF, 0xD8, 0xFF, 0xE1];
        jpeg.extend_from_slice(&((app1.len() + 2) as u16).to_be_bytes());
        jpeg.extend_from_slice(&app1);
        jpeg.extend_from_slice(&[0xFF, 0xD9]);
        jpeg
    }

    #[test]
    fn accepts_xiaomi_sha1_only_json_in_tiff_exif_type7_and_type2_le_be_and_optional_ext() {
        let sha = "abcdef0123456789abcdef0123456789abcdef01";
        let sha_upper = "ABCDEF0123456789ABCDEF0123456789ABCDEF01";

        // 1. type=7 (UNDEFINED): ASCII\0\0\0{"sha1":"<40-hex>"} (no "ext"!)
        let comment_t7 = format!("ASCII\0\0\0{{\"sha1\":\"{sha}\"}}");
        let jpeg_t7 = wrap_tiff_in_jpeg(&build_tiff_with_typed_comment(comment_t7.as_bytes(), 7, true));
        assert_eq!(detect_slim_sha1_slice(&jpeg_t7), SlimDetectResult::Found(sha.to_string()));

        // 2. type=2 (ASCII): raw NUL-terminated JSON without 8-byte prefix (LE "II" and BE "MM")
        let comment_t2 = format!("{{\"sha1\":\"{sha}\",\"ext\":\"jpg\"}}\0");
        let jpeg_t2_le = wrap_tiff_in_jpeg(&build_tiff_with_typed_comment(comment_t2.as_bytes(), 2, true));
        let jpeg_t2_be = wrap_tiff_in_jpeg(&build_tiff_with_typed_comment(comment_t2.as_bytes(), 2, false));
        assert_eq!(detect_slim_sha1_slice(&jpeg_t2_le), SlimDetectResult::Found(sha.to_string()));
        assert_eq!(detect_slim_sha1_slice(&jpeg_t2_be), SlimDetectResult::Found(sha.to_string()));

        // type=2 (ASCII) without "ext" in both LE and BE
        let comment_t2_no_ext = format!("{{\"sha1\":\"{sha_upper}\"}}\0");
        let jpeg_t2_no_ext_le =
            wrap_tiff_in_jpeg(&build_tiff_with_typed_comment(comment_t2_no_ext.as_bytes(), 2, true));
        let jpeg_t2_no_ext_be =
            wrap_tiff_in_jpeg(&build_tiff_with_typed_comment(comment_t2_no_ext.as_bytes(), 2, false));
        assert_eq!(detect_slim_sha1_slice(&jpeg_t2_no_ext_le), SlimDetectResult::Found(sha.to_string()));
        assert_eq!(detect_slim_sha1_slice(&jpeg_t2_no_ext_be), SlimDetectResult::Found(sha.to_string()));

        // 3. Mixed-case ext ("HEIC") and empty / null ext
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"ext":"HEIC","sha1":"{sha_upper}"}}"#)).as_deref(),
            Some(sha)
        );
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"sha1":"{sha}","ext":""}}"#)).as_deref(),
            Some(sha)
        );
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"sha1":"{sha}","ext":null}}"#)).as_deref(),
            Some(sha)
        );
    }

    #[test]
    fn rejects_bare_sha1_extra_keys_invalid_ext_and_sha1_only_in_jpeg_com() {
        let sha = "0123456789abcdef0123456789abcdef01234567";

        // Bare 40-hex string MUST be rejected
        assert_eq!(parse_xiaomi_slim_sha1(sha), None);
        assert_eq!(parse_xiaomi_slim_sha1(&format!("ASCII\0\0\0{sha}")), None);

        // Extra keys MUST be rejected
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"app":"other","sha1":"{sha}"}}"#)),
            None
        );
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"app":"other","sha1":"{sha}","ext":"jpg"}}"#)),
            None
        );

        // Invalid ext values MUST be rejected
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"sha1":"{sha}","ext":"../jpg"}}"#)),
            None
        );
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"sha1":"{sha}","ext":"a\\b"}}"#)),
            None
        );
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"sha1":"{sha}","ext":"a b"}}"#)),
            None
        );
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(r#"{{"sha1":"{sha}","ext":123}}"#)),
            None
        );
        assert_eq!(
            parse_xiaomi_slim_sha1(&format!(
                r#"{{"sha1":"{sha}","ext":"12345678901234567"}}"#
            )),
            None
        );

        // JPEG COM (0xFE) with {"sha1":"..."} (no "ext") MUST return NoneParsed (not Found!)
        let sha_only_json = format!(r#"{{"sha1":"{sha}"}}"#);
        let mut jpeg_com_no_ext = vec![0xFF, 0xD8, 0xFF, 0xFE];
        jpeg_com_no_ext.extend_from_slice(&((sha_only_json.len() + 2) as u16).to_be_bytes());
        jpeg_com_no_ext.extend_from_slice(sha_only_json.as_bytes());
        jpeg_com_no_ext.extend_from_slice(&[0xFF, 0xD9]);
        assert_eq!(
            detect_slim_sha1_slice(&jpeg_com_no_ext),
            SlimDetectResult::NoneParsed
        );

        // Whereas TIFF EXIF UserComment (0x9286) with the exact same {"sha1":"..."} MUST return Found
        let jpeg_exif_no_ext =
            wrap_tiff_in_jpeg(&build_tiff_with_typed_comment(sha_only_json.as_bytes(), 2, true));
        assert_eq!(
            detect_slim_sha1_slice(&jpeg_exif_no_ext),
            SlimDetectResult::Found(sha.to_string())
        );
    }

    fn build_mp4_box(box_type: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(8 + payload.len());
        out.extend_from_slice(&((8 + payload.len()) as u32).to_be_bytes());
        out.extend_from_slice(box_type);
        out.extend_from_slice(payload);
        out
    }

    fn build_quicktime_meta_payload(keys: &[&[u8]], items: &[(u32, &str)]) -> Vec<u8> {
        let mut keys_entries = Vec::new();
        for key in keys {
            keys_entries.extend_from_slice(&((8 + key.len()) as u32).to_be_bytes());
            keys_entries.extend_from_slice(b"mdta");
            keys_entries.extend_from_slice(key);
        }
        let mut keys_payload = Vec::new();
        keys_payload.extend_from_slice(&0u32.to_be_bytes()); // ver/flags
        keys_payload.extend_from_slice(&(keys.len() as u32).to_be_bytes());
        keys_payload.extend_from_slice(&keys_entries);
        let keys_box = build_mp4_box(b"keys", &keys_payload);

        let mut ilst_payload = Vec::new();
        for &(idx, val) in items {
            let mut data_payload = Vec::new();
            data_payload.extend_from_slice(&1u32.to_be_bytes()); // UTF-8
            data_payload.extend_from_slice(&0u32.to_be_bytes()); // locale
            data_payload.extend_from_slice(val.as_bytes());
            let data_box = build_mp4_box(b"data", &data_payload);

            ilst_payload.extend_from_slice(&((8 + data_box.len()) as u32).to_be_bytes());
            ilst_payload.extend_from_slice(&idx.to_be_bytes());
            ilst_payload.extend_from_slice(&data_box);
        }
        let ilst_box = build_mp4_box(b"ilst", &ilst_payload);

        let mut meta_payload = Vec::new();
        meta_payload.extend_from_slice(&0u32.to_be_bytes()); // FullBox ver/flags
        meta_payload.extend_from_slice(&keys_box);
        meta_payload.extend_from_slice(&ilst_box);
        meta_payload
    }

    #[test]
    fn detects_hyperos_xiaomi15pro_7key_com_xiaomi_micloud_sha1_and_nested_udta_meta() {
        let decoy_sha = "1111111111111111111111111111111111111111";
        let real_sha = "9f8e7d6c5b4a32109f8e7d6c5b4a32109f8e7d6c";
        let keys: &[&[u8]] = &[
            b"com.android.version",
            b"com.android.capture.fps",
            b"com.xiaomi.capture_framerate",
            b"com.xiaomi.normal_video",
            b"com.xiaomi.hdr",
            b"com.xiaomi.micloud.sha1", // 1-based entry 6 (Xiaomi 15 Pro layout)
            b"com.xiaomi.other_tag",
        ];
        let items = [
            (1, "15"),
            (2, "60"),
            (3, decoy_sha), // unrelated 40-hex in another key MUST NOT match
            (4, "1"),
            (5, "0"),
            (6, real_sha),
            (7, "extra"),
        ];
        let meta_box = build_mp4_box(b"meta", &build_quicktime_meta_payload(keys, &items));

        // 1. moov -> meta (standard Xiaomi 15 Pro layout)
        let ftyp = build_mp4_box(b"ftyp", b"isom\0\0\0\0");
        let moov_meta = build_mp4_box(b"moov", &meta_box);
        let mut mp4_moov_meta = ftyp.clone();
        mp4_moov_meta.extend_from_slice(&moov_meta);
        assert_eq!(
            detect_slim_sha1_slice(&mp4_moov_meta),
            SlimDetectResult::Found(real_sha.to_string())
        );

        // 2. moov -> udta -> meta (nested udta layout)
        let udta = build_mp4_box(b"udta", &meta_box);
        let moov_udta = build_mp4_box(b"moov", &udta);
        let mut mp4_nested = ftyp.clone();
        mp4_nested.extend_from_slice(&moov_udta);
        assert_eq!(
            detect_slim_sha1_slice(&mp4_nested),
            SlimDetectResult::Found(real_sha.to_string())
        );

        // 3. Top-level meta box
        let mut mp4_top_meta = ftyp.clone();
        mp4_top_meta.extend_from_slice(&meta_box);
        assert_eq!(
            detect_slim_sha1_slice(&mp4_top_meta),
            SlimDetectResult::Found(real_sha.to_string())
        );

        // 4. Structured keys box WITHOUT any MiCloud key MUST return None even if another item's
        //    value mentions "com.xiaomi.micloud.sha1" and item 1 holds a 40-hex hash!
        let non_mi_keys: &[&[u8]] = &[b"com.other.hash", b"com.other.note"];
        let non_mi_items = [(1, decoy_sha), (2, "mention com.xiaomi.micloud.sha1 here")];
        let non_mi_meta = build_quicktime_meta_payload(non_mi_keys, &non_mi_items);
        assert_eq!(extract_micloud_sha1_from_bytes(&non_mi_meta), None);
    }

    #[test]
    fn truncated_or_corrupt_jpeg_png_webp_returns_unsupported_for_fallback() {
        // Truncated JPEG (APP1 segment length exceeds file length) -> Unsupported
        let truncated_jpeg = vec![
            0xFF, 0xD8, 0xFF, 0xE1, 0x00, 0x80, b'E', b'x', b'i', b'f', 0x00, 0x00,
        ];
        assert_eq!(
            detect_slim_sha1_slice(&truncated_jpeg),
            SlimDetectResult::Unsupported
        );

        // Out-of-sync JPEG marker before SOS/EOI -> Unsupported
        let corrupt_jpeg = vec![
            0xFF, 0xD8, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC, 0xDE, 0xF0, 0xFF, 0xD9,
        ];
        assert_eq!(
            detect_slim_sha1_slice(&corrupt_jpeg),
            SlimDetectResult::Unsupported
        );

        // Truncated PNG (chunk length exceeds file length, no IEND) -> Unsupported
        let mut truncated_png = b"\x89PNG\r\n\x1a\n".to_vec();
        truncated_png.extend_from_slice(&500u32.to_be_bytes());
        truncated_png.extend_from_slice(b"IDAT");
        truncated_png.extend_from_slice(&[1, 2, 3, 4]);
        assert_eq!(
            detect_slim_sha1_slice(&truncated_png),
            SlimDetectResult::Unsupported
        );

        // Clean normal PNG with IEND -> NoneParsed
        let mut clean_png = b"\x89PNG\r\n\x1a\n".to_vec();
        clean_png.extend_from_slice(&0u32.to_be_bytes());
        clean_png.extend_from_slice(b"IEND");
        clean_png.extend_from_slice(&[0, 0, 0, 0]);
        assert_eq!(
            detect_slim_sha1_slice(&clean_png),
            SlimDetectResult::NoneParsed
        );

        // Truncated WebP -> Unsupported
        let mut truncated_webp = b"RIFF".to_vec();
        truncated_webp.extend_from_slice(&100u32.to_le_bytes());
        truncated_webp.extend_from_slice(b"WEBP");
        truncated_webp.extend_from_slice(b"VP8 ");
        truncated_webp.extend_from_slice(&90u32.to_le_bytes());
        truncated_webp.extend_from_slice(&[0u8; 8]);
        assert_eq!(
            detect_slim_sha1_slice(&truncated_webp),
            SlimDetectResult::Unsupported
        );

        // Clean normal WebP -> NoneParsed
        let mut clean_webp = b"RIFF".to_vec();
        clean_webp.extend_from_slice(&16u32.to_le_bytes());
        clean_webp.extend_from_slice(b"WEBP");
        clean_webp.extend_from_slice(b"VP8 ");
        clean_webp.extend_from_slice(&4u32.to_le_bytes());
        clean_webp.extend_from_slice(&[1, 2, 3, 4]);
        assert_eq!(
            detect_slim_sha1_slice(&clean_webp),
            SlimDetectResult::NoneParsed
        );
    }
}
