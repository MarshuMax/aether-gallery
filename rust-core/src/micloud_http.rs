use crate::exif_parser::{self, SlimDetectResult};
use crate::hasher::{
    compute_kss_hashes_path, compute_kss_hashes_raw_fd, compute_kss_hashes_reader, to_lower_hex,
    FileHashSummary, PreadReader, KSS_BLOCK_SIZE,
};
use crate::micloud_types::*;
use base64::Engine;
use once_cell::sync::Lazy;
use ring::digest::{Context as RingContext, SHA1_FOR_LEGACY_USE_ONLY};
use serde_json::{json, Value};
use std::fs::{self, File};
use std::io::{BufWriter, Cursor, Read, Write};
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const MAX_RATE_LIMIT_RETRIES: usize = 3;
const MAX_TRANSPORT_RETRIES: usize = 3;
const CODE_RATE_LIMITED_API: i32 = 50002;
const MAX_CONTINUE_UPLOAD_ITERATIONS: usize = 64;
const MAX_BATCH_DELETE_SIZE: usize = 200;
const MAX_TASK_POLL_ATTEMPTS: usize = 300;
const DOWNLOAD_BUF_SIZE: usize = 64 * 1024;
const MAX_IN_MEMORY_DOWNLOAD_BYTES: u64 = 64 * 1024 * 1024;
const MAX_THUMBNAIL_BYTES: u64 = 16 * 1024 * 1024;

const MAX_SAFE_REDIRECTS: usize = 5;

static HTTP_AGENT: Lazy<ureq::Agent> = Lazy::new(|| {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(20))
        .timeout_read(Duration::from_secs(90))
        .timeout_write(Duration::from_secs(120))
        .max_idle_connections_per_host(8)
        .redirects(0)
        .user_agent("Mozilla/5.0 (Linux; Android 15; Xiaomi 15 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Aether/2.3.0")
        .build()
});

/// Non-pooling HTTP agent used whenever a retry needs a guaranteed fresh TCP dial
/// (`ureq 2.12.1` ignores `Connection: close` when looking up idle pooled sockets and errors
/// with `os error 103` on HyperOS `SOCK_DESTROY`-ed sockets instead of discarding them).
static FRESH_HTTP_AGENT: Lazy<ureq::Agent> = Lazy::new(|| {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(20))
        .timeout_read(Duration::from_secs(90))
        .timeout_write(Duration::from_secs(120))
        .max_idle_connections(0)
        .max_idle_connections_per_host(0)
        .redirects(0)
        .user_agent("Mozilla/5.0 (Linux; Android 15; Xiaomi 15 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Aether/2.3.0")
        .build()
});

/// Short-timeout, zero-idle-pool HTTP agent for concurrent cloud pre-release verification and
/// thumbnail fetches so HyperOS standby `SOCK_DESTROY` can never poison probe retries with
/// `os error 103`, and a stalled endpoint can never hang a batch release.
static VERIFY_HTTP_AGENT: Lazy<ureq::Agent> = Lazy::new(|| {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(10))
        .timeout_read(Duration::from_secs(15))
        .timeout_write(Duration::from_secs(15))
        .max_idle_connections(0)
        .max_idle_connections_per_host(0)
        .redirects(0)
        .user_agent("Mozilla/5.0 (Linux; Android 15; Xiaomi 15 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Aether/2.3.0")
        .build()
});

fn select_agent(base: &'static ureq::Agent, fresh: bool) -> &'static ureq::Agent {
    if fresh && std::ptr::eq(base, &*HTTP_AGENT) {
        &FRESH_HTTP_AGENT
    } else {
        base
    }
}

enum SafeBody<'a> {
    None,
    Form(&'a [(&'a str, &'a str)]),
    Bytes {
        content_type: &'a str,
        data: &'a [u8],
    },
}

/// Executes an HTTP call with manual redirect handling (`redirects(0)`):
/// - Enforces HTTPS (or loopback HTTP for unit tests) on every hop and blocks `https -> http` downgrade.
/// - Attaches `Cookie` ONLY when `should_attach_mi_cookies(hop_url, mi_base_url)` is true.
/// - Refuses cross-origin `307`/`308` (or body-carrying) redirects when authenticated so `serviceToken`
///   in POST form bodies can never leak to third-party origins.
fn execute_with_safe_redirects(
    base_agent: &'static ureq::Agent,
    initial_method: &str,
    initial_url: &str,
    extra_headers: &[(&str, &str)],
    mi_cookie: Option<&str>,
    mi_base_url: Option<&str>,
    initial_body: SafeBody<'_>,
    fresh: bool,
) -> Result<ureq::Response, ureq::Error> {
    let agent = select_agent(base_agent, fresh);
    let mut current_url = initial_url.to_string();
    let mut current_method = initial_method.to_string();
    let mut drop_body = false;

    for hop in 0..=MAX_SAFE_REDIRECTS {
        let mut req = agent.request(&current_method, &current_url);
        if fresh {
            req = req.set("Connection", "close");
        }
        for (k, v) in extra_headers {
            req = req.set(k, v);
        }
        let attach_cookie = match (mi_cookie, mi_base_url) {
            (Some(c), Some(base)) if should_attach_mi_cookies(&current_url, base) => Some(c),
            _ => None,
        };
        if let Some(c) = attach_cookie {
            req = req.set("Cookie", c);
        }

        let resp = if drop_body {
            req.call()?
        } else {
            match initial_body {
                SafeBody::None => req.call()?,
                SafeBody::Form(pairs) => req.send_form(pairs)?,
                SafeBody::Bytes { content_type, data } => {
                    req.set("Content-Type", content_type).send_bytes(data)?
                }
            }
        };

        let status = resp.status();
        if matches!(status, 301 | 302 | 303 | 307 | 308) {
            if hop >= MAX_SAFE_REDIRECTS {
                return Err(ureq::Error::Status(status, resp));
            }
            let Some(loc) = resp.header("location") else {
                return Ok(resp);
            };
            let Ok(cur_parsed) = url::Url::parse(&current_url) else {
                return Err(ureq::Error::Status(status, resp));
            };
            let Ok(next_parsed) = cur_parsed.join(loc.trim()) else {
                return Err(ureq::Error::Status(status, resp));
            };
            // Block https -> http downgrade and any non-loopback cleartext redirect target.
            let next_scheme = next_parsed.scheme();
            let next_host_loopback = next_parsed
                .host_str()
                .map(is_loopback_host)
                .unwrap_or(false);
            if cur_parsed.scheme() == "https" && next_scheme != "https" {
                return Err(ureq::Error::Status(status, resp));
            }
            if next_scheme != "https" && !(next_scheme == "http" && next_host_loopback) {
                return Err(ureq::Error::Status(status, resp));
            }

            let next_url = next_parsed.to_string();
            let preserve_body = matches!(status, 307 | 308);
            let has_body = !drop_body && !matches!(initial_body, SafeBody::None);
            if has_body && preserve_body && mi_cookie.is_some() {
                let trusted = mi_base_url
                    .map(|base| should_attach_mi_cookies(&next_url, base))
                    .unwrap_or(false);
                if !trusted {
                    // Never forward authenticated POST form body (containing serviceToken) cross-origin.
                    return Err(ureq::Error::Status(status, resp));
                }
            }
            if !preserve_body && !current_method.eq_ignore_ascii_case("GET") && !current_method.eq_ignore_ascii_case("HEAD") {
                current_method = "GET".to_string();
                drop_body = true;
            }
            current_url = next_url;
            continue;
        }
        return Ok(resp);
    }
    unreachable!()
}

#[derive(Default)]
struct GalleryRuntimeState {
    prepared_user_id: Option<String>,
    prepared_service_token: Option<String>,
    e2ee_user_id: Option<String>,
    e2ee_enabled: bool,
    last_list_call: Option<Instant>,
}

static GALLERY_STATE: Lazy<Mutex<GalleryRuntimeState>> =
    Lazy::new(|| Mutex::new(GalleryRuntimeState::default()));
static PREPARE_LOCK: Lazy<Mutex<()>> = Lazy::new(|| Mutex::new(()));
static PREPARE_EPOCH: AtomicU64 = AtomicU64::new(1);

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn cookie_header(cfg: &RustSessionConfig) -> String {
    format!("serviceToken={}; userId={}", cfg.service_token, cfg.user_id)
}

fn sync_active_token(active_cfg: &mut RustSessionConfig, cookies: &RefreshedCookies) {
    if let Some(ref fresh_token) = cookies.service_token {
        if !fresh_token.is_empty() && active_cfg.service_token != *fresh_token {
            active_cfg.service_token = fresh_token.clone();
            update_gallery_session_token(&active_cfg.user_id, fresh_token);
        }
    }
}

fn sanitize_transport_error(t: &ureq::Transport) -> String {
    sanitize_url_for_log(&t.to_string())
}

fn is_retryable_presend_kind(kind: ureq::ErrorKind) -> bool {
    matches!(
        kind,
        ureq::ErrorKind::Dns
            | ureq::ErrorKind::ConnectionFailed
            | ureq::ErrorKind::ProxyConnect
    )
}

/// Strictly pre-send-only retry predicate for non-idempotent POST requests:
/// ONLY retries DNS resolution, TCP connect, or proxy connect failures — NEVER `Io`,
/// read timeout, connection reset, or broken pipe after the request may have been sent.
fn is_retryable_presend_transport(t: &ureq::Transport) -> bool {
    is_retryable_presend_kind(t.kind())
}

fn is_retryable_transport(t: &ureq::Transport) -> bool {
    if matches!(
        t.kind(),
        ureq::ErrorKind::Dns
            | ureq::ErrorKind::ConnectionFailed
            | ureq::ErrorKind::Io
            | ureq::ErrorKind::ProxyConnect
    ) {
        return true;
    }
    let lower = t.to_string().to_ascii_lowercase();
    lower.contains("os error 103")
        || lower.contains("os error 104")
        || lower.contains("connection abort")
        || lower.contains("connection reset")
        || lower.contains("broken pipe")
        || lower.contains("unexpected eof")
        || lower.contains("dns failed")
}

fn call_with_transport_retry_pred<F>(
    max_attempts: usize,
    is_retryable: fn(&ureq::Transport) -> bool,
    mut make_call: F,
) -> Result<ureq::Response, ureq::Error>
where
    F: FnMut(bool) -> Result<ureq::Response, ureq::Error>,
{
    let attempts = max_attempts.max(1);
    let backoffs_ms = [250u64, 800u64, 1500u64];
    for attempt in 0..attempts {
        let force_fresh_conn = attempt > 0;
        match make_call(force_fresh_conn) {
            Ok(resp) => return Ok(resp),
            Err(ureq::Error::Transport(t))
                if attempt + 1 < attempts && is_retryable(&t) =>
            {
                let delay_ms = backoffs_ms.get(attempt).copied().unwrap_or(1000);
                std::thread::sleep(Duration::from_millis(delay_ms));
            }
            Err(other) => return Err(other),
        }
    }
    unreachable!()
}

/// Executes an idempotent HTTP call with automatic retry on transient mobile transport failures
/// (`Dns`, `ConnectionFailed`, stale keep-alive `ECONNABORTED`/`ECONNRESET`).
/// Passes `force_fresh_conn = true` on retries so the caller routes through `FRESH_HTTP_AGENT`
/// (zero idle connection pool) and bypasses dead HyperOS `SOCK_DESTROY`-ed sockets.
fn call_with_transport_retry<F>(
    max_attempts: usize,
    make_call: F,
) -> Result<ureq::Response, ureq::Error>
where
    F: FnMut(bool) -> Result<ureq::Response, ureq::Error>,
{
    call_with_transport_retry_pred(max_attempts, is_retryable_transport, make_call)
}

/// Executes a non-idempotent POST call with pre-send-only transport retries
/// (`Dns`, `ConnectionFailed`, `ProxyConnect`) so a request that may already have reached
/// the server is never re-sent to create duplicate cloud entries.
fn call_with_presend_transport_retry<F>(
    max_attempts: usize,
    make_call: F,
) -> Result<ureq::Response, ureq::Error>
where
    F: FnMut(bool) -> Result<ureq::Response, ureq::Error>,
{
    call_with_transport_retry_pred(max_attempts, is_retryable_presend_transport, make_call)
}

fn read_to_end_capped<R: Read>(
    reader: R,
    max_bytes: u64,
    label: &str,
) -> Result<Vec<u8>, MiCloudError> {
    let mut limited = reader.take(max_bytes.saturating_add(1));
    let mut out = Vec::new();
    let mut buf = [0u8; 32 * 1024];
    loop {
        let n = match limited.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => n,
            Err(ref e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(MiCloudError::network_error(format!("{label}: {e}"))),
        };
        if (out.len() as u64).saturating_add(n as u64) > max_bytes {
            return Err(MiCloudError::storage_error(
                format!("{label}超出内存安全上限 ({} MiB)", max_bytes / (1024 * 1024)),
                50005,
            ));
        }
        out.extend_from_slice(&buf[..n]);
    }
    Ok(out)
}

fn validate_http_url(url_str: &str, field_name: &str) -> Result<(), MiCloudError> {
    let parsed = url::Url::parse(url_str)
        .map_err(|_| MiCloudError::storage_error(format!("{field_name} 非法"), 50005))?;
    let is_loopback = parsed.host_str().map(is_loopback_host).unwrap_or(false);
    if parsed.scheme() == "https" || (parsed.scheme() == "http" && is_loopback) {
        return Ok(());
    }
    Err(MiCloudError::storage_error(
        format!("{field_name} 仅支持 HTTPS 安全协议"),
        50005,
    ))
}

/// Full reset (e.g., user logout or account switch). Bumps epoch so in-flight prepares cannot
/// write stale state back.
pub fn reset_gallery_prepare_state() {
    PREPARE_EPOCH.fetch_add(1, Ordering::SeqCst);
    let mut g = GALLERY_STATE.lock().unwrap_or_else(|e| e.into_inner());
    *g = GalleryRuntimeState::default();
}

/// Invalidates Gallery `/prepare` cache after a full STS re-login while preserving the
/// `last_list_call` rate-limiting window so back-to-back calls do not trigger HTTP 503.
pub fn invalidate_gallery_prepare_keep_rate_limit() {
    PREPARE_EPOCH.fetch_add(1, Ordering::SeqCst);
    let mut g = GALLERY_STATE.lock().unwrap_or_else(|e| e.into_inner());
    g.prepared_user_id = None;
    g.prepared_service_token = None;
}

/// Token-rotation update for the SAME user: preserves `last_list_call` rate-limiting window
/// and `e2ee_enabled` status without forcing a redundant `/prepare` round-trip.
pub fn update_gallery_session_token(user_id: &str, service_token: &str) {
    let mut g = GALLERY_STATE.lock().unwrap_or_else(|e| e.into_inner());
    if g.prepared_user_id.as_deref() == Some(user_id) {
        g.prepared_service_token = Some(service_token.to_string());
    } else if g.prepared_user_id.is_some() {
        PREPARE_EPOCH.fetch_add(1, Ordering::SeqCst);
        *g = GalleryRuntimeState::default();
    }
}

fn build_imi_url(base: &str, segments: &[&str], query: &[(&str, String)]) -> Result<String, MiCloudError> {
    let mut url = url::Url::parse(base.trim_end_matches('/'))
        .map_err(|e| MiCloudError::invalid_params(format!("非法基础 URL: {e}"), 10008))?;
    {
        let mut path_segs = url
            .path_segments_mut()
            .map_err(|_| MiCloudError::invalid_params("基础 URL 无法拼接路径", 10008))?;
        path_segs.pop_if_empty();
        for seg in segments {
            if !seg.is_empty() {
                path_segs.push(seg);
            }
        }
    }
    if !query.is_empty() {
        let mut pairs = url.query_pairs_mut();
        for (k, v) in query {
            pairs.append_pair(k, v);
        }
    }
    Ok(url.to_string())
}

fn extract_cookies_from_response(resp: &ureq::Response, i_mi_base_url: &str) -> RefreshedCookies {
    if !should_attach_mi_cookies(resp.get_url(), i_mi_base_url) {
        return RefreshedCookies::default();
    }
    let headers = resp.all("set-cookie");
    parse_valid_set_cookies(&headers)
}

fn map_status_error_response(
    code: u16,
    resp: ureq::Response,
    i_mi_base_url: &str,
    cookies_out: &mut RefreshedCookies,
) -> MiCloudError {
    let ck = extract_cookies_from_response(&resp, i_mi_base_url);
    cookies_out.merge(ck);
    if code == 401 {
        return MiCloudError::unauthorized("小米云会话已过期，请重新登录");
    }
    // Inspect non-2xx JSON body for nested Xiaomi `code: 401` / `R: 401` or structured reason.
    if let Ok(body) = resp.into_string() {
        if let Ok(json) = parse_mi_json(&body) {
            if val_i32(&json, "code") == Some(401) || val_i32(&json, "R") == Some(401) {
                return MiCloudError::unauthorized("小米云会话已过期，请重新登录");
            }
            if let Some(err_code) = val_i32(&json, "code").filter(|&c| c != 0) {
                return map_micloud_error(err_code, &json);
            }
            if let Some(r_code) = val_i32(&json, "R").filter(|&c| c != 0) {
                return map_micloud_error(r_code, &json);
            }
        }
    }
    MiCloudError::api_error(code as i32, format!("小米云请求失败 (HTTP {code})"))
}

fn execute_imi_get_json_with_agent(
    agent: &'static ureq::Agent,
    cfg: &RustSessionConfig,
    segments: &[&str],
    query: &[(&str, String)],
    cookies_out: &mut RefreshedCookies,
) -> Result<Value, MiCloudError> {
    let url = build_imi_url(&cfg.i_mi_base_url, segments, query)?;
    let cookie = cookie_header(cfg);
    let resp = match call_with_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
        execute_with_safe_redirects(
            agent,
            "GET",
            &url,
            &[],
            Some(&cookie),
            Some(&cfg.i_mi_base_url),
            SafeBody::None,
            fresh,
        )
    }) {
        Ok(r) => r,
        Err(ureq::Error::Status(code, r)) => {
            return Err(map_status_error_response(code, r, &cfg.i_mi_base_url, cookies_out));
        }
        Err(ureq::Error::Transport(t)) => {
            return Err(MiCloudError::network_error(format!(
                "网络请求失败: {}",
                sanitize_transport_error(&t)
            )));
        }
    };
    parse_validated_imi_response(resp, &cfg.i_mi_base_url, cookies_out)
}

fn execute_imi_get_json(
    cfg: &RustSessionConfig,
    segments: &[&str],
    query: &[(&str, String)],
    cookies_out: &mut RefreshedCookies,
) -> Result<Value, MiCloudError> {
    execute_imi_get_json_with_agent(&HTTP_AGENT, cfg, segments, query, cookies_out)
}

fn execute_imi_post_form(
    cfg: &RustSessionConfig,
    segments: &[&str],
    params: &[(&str, &str)],
    cookies_out: &mut RefreshedCookies,
) -> Result<Value, MiCloudError> {
    let url = build_imi_url(&cfg.i_mi_base_url, segments, &[])?;
    let mut form_pairs: Vec<(&str, &str)> = Vec::with_capacity(params.len() + 1);
    form_pairs.extend_from_slice(params);
    form_pairs.push(("serviceToken", &cfg.service_token));
    let cookie = cookie_header(cfg);

    let resp = match call_with_presend_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
        execute_with_safe_redirects(
            &HTTP_AGENT,
            "POST",
            &url,
            &[],
            Some(&cookie),
            Some(&cfg.i_mi_base_url),
            SafeBody::Form(&form_pairs),
            fresh,
        )
    }) {
        Ok(r) => r,
        Err(ureq::Error::Status(code, r)) => {
            return Err(map_status_error_response(code, r, &cfg.i_mi_base_url, cookies_out));
        }
        Err(ureq::Error::Transport(t)) => {
            return Err(MiCloudError::network_error(format!(
                "网络请求失败: {}",
                sanitize_transport_error(&t)
            )));
        }
    };
    parse_validated_imi_response(resp, &cfg.i_mi_base_url, cookies_out)
}

fn parse_validated_imi_response(
    resp: ureq::Response,
    i_mi_base_url: &str,
    cookies_out: &mut RefreshedCookies,
) -> Result<Value, MiCloudError> {
    let status = resp.status();
    let ck = extract_cookies_from_response(&resp, i_mi_base_url);
    cookies_out.merge(ck);
    let body = resp
        .into_string()
        .map_err(|e| MiCloudError::network_error(format!("读取响应失败: {e}")))?;

    if status == 401 {
        return Err(MiCloudError::unauthorized("小米云会话已过期，请重新登录"));
    }
    if !(200..=299).contains(&status) {
        return Err(MiCloudError::api_error(
            status as i32,
            format!("小米云请求失败 (HTTP {status})"),
        ));
    }

    let json = parse_mi_json(&body)?;
    if let Some(code) = val_i32(&json, "code") {
        if code != 0 {
            return Err(map_micloud_error(code, &json));
        }
    }
    if let Some(r_code) = val_i32(&json, "R") {
        if r_code != 0 {
            return Err(map_micloud_error(r_code, &json));
        }
    }
    if let Some(result_str) = val_str(&json, "result") {
        if !result_str.eq_ignore_ascii_case("ok") {
            let code = val_i32(&json, "code").filter(|&c| c != 0).unwrap_or(-1);
            return Err(map_micloud_error(code, &json));
        }
    }
    Ok(json)
}

fn ensure_gallery_prepared(
    cfg: &RustSessionConfig,
    cookies_out: &mut RefreshedCookies,
) -> Result<(), MiCloudError> {
    // Fast path: already prepared for this user & token.
    {
        let state = GALLERY_STATE.lock().unwrap_or_else(|e| e.into_inner());
        if state.prepared_user_id.as_deref() == Some(cfg.user_id.as_str())
            && state.prepared_service_token.as_deref() == Some(cfg.service_token.as_str())
        {
            return Ok(());
        }
    }

    // Single-flight prepare lock prevents thundering herd across concurrent JNI calls.
    let _prepare_guard = PREPARE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let epoch_before = PREPARE_EPOCH.load(Ordering::SeqCst);
    {
        let state = GALLERY_STATE.lock().unwrap_or_else(|e| e.into_inner());
        if state.prepared_user_id.as_deref() == Some(cfg.user_id.as_str())
            && state.prepared_service_token.as_deref() == Some(cfg.service_token.as_str())
        {
            return Ok(());
        }
    }

    let mut active_cfg = cfg.clone();
    let mut detected_e2ee = false;
    // Best-effort E2EE keybag check
    if let Ok(url) = build_imi_url(
        &active_cfg.i_mi_base_url,
        &["mic", "keybag", "v1", "getEncInfo"],
        &[
            ("hsid", "2".to_string()),
            ("appId", "micloud".to_string()),
            ("ts", now_ms().to_string()),
        ],
    ) {
        let cookie = cookie_header(&active_cfg);
        if let Ok(resp) = call_with_transport_retry(2, |fresh| {
            execute_with_safe_redirects(
                &HTTP_AGENT,
                "GET",
                &url,
                &[],
                Some(&cookie),
                Some(&active_cfg.i_mi_base_url),
                SafeBody::None,
                fresh,
            )
        }) {
            let ck = extract_cookies_from_response(&resp, &active_cfg.i_mi_base_url);
            cookies_out.merge(ck);
            sync_active_token(&mut active_cfg, cookies_out);
            if let Ok(raw) = resp.into_string() {
                if let Ok(parsed) = parse_mi_json(&raw) {
                    let st = parsed
                        .get("data")
                        .and_then(|d| val_str(d, "e2eeStatus"))
                        .or_else(|| val_str(&parsed, "e2eeStatus"));
                    if is_e2ee_status_enabled(st) {
                        detected_e2ee = true;
                    }
                }
            }
        }
    }

    execute_imi_post_form(
        &active_cfg,
        &["gallery", "user", "lite", "index", "prepare"],
        &[],
        cookies_out,
    )?;

    // Only commit state if no account reset raced while network I/O was in flight.
    if PREPARE_EPOCH.load(Ordering::SeqCst) == epoch_before {
        let mut g = GALLERY_STATE.lock().unwrap_or_else(|e| e.into_inner());
        g.prepared_user_id = Some(active_cfg.user_id.clone());
        g.prepared_service_token = Some(
            cookies_out
                .service_token
                .clone()
                .unwrap_or_else(|| active_cfg.service_token.clone()),
        );
        if detected_e2ee {
            g.e2ee_user_id = Some(active_cfg.user_id.clone());
            g.e2ee_enabled = true;
        }
    }
    Ok(())
}

fn wait_gallery_list_rate_limit(list_gap_ms: u64) {
    if list_gap_ms == 0 {
        return;
    }
    let gap = Duration::from_millis(list_gap_ms);
    let sleep_dur = {
        let mut state = GALLERY_STATE.lock().unwrap_or_else(|e| e.into_inner());
        let now = Instant::now();
        let next_slot = state
            .last_list_call
            .map(|prev| prev + gap)
            .unwrap_or(now)
            .max(now);
        let wait = next_slot.checked_duration_since(now);
        state.last_list_call = Some(next_slot);
        wait
    };
    if let Some(d) = sleep_dur {
        if !d.is_zero() {
            std::thread::sleep(d);
        }
    }
}

fn get_gallery_list_with_retry(
    cfg: &RustSessionConfig,
    segments: &[&str],
    base_query: &[(&str, String)],
    cookies_out: &mut RefreshedCookies,
) -> Result<Value, MiCloudError> {
    let mut attempt = 0usize;
    loop {
        wait_gallery_list_rate_limit(cfg.list_gap_ms);
        let mut q = base_query.to_vec();
        q.push(("ts", now_ms().to_string()));
        match execute_imi_get_json(cfg, segments, &q, cookies_out) {
            Ok(v) => return Ok(v),
            Err(err) => {
                let is_rate_limited = err.kind == "API_ERROR"
                    && (err.code == 503 || err.code == CODE_RATE_LIMITED_API);
                if !is_rate_limited || attempt >= MAX_RATE_LIMIT_RETRIES {
                    return Err(err);
                }
                let backoff_ms = if cfg.list_gap_ms > 0 {
                    cfg.list_gap_ms * (attempt as u64 + 1)
                } else {
                    10
                };
                std::thread::sleep(Duration::from_millis(backoff_ms));
                attempt += 1;
            }
        }
    }
}

// =============================================================================
// Public Cloud Operations (Shared Quota + Xiaomi Cloud Gallery + Xiaomi Drive)
// =============================================================================

pub fn get_quota(cfg: &RustSessionConfig) -> Result<(RustCloudQuota, RefreshedCookies), MiCloudError> {
    let mut cookies = RefreshedCookies::default();
    let root = execute_imi_get_json(
        cfg,
        &["status", "alldetail"],
        &[("ts", now_ms().to_string())],
        &mut cookies,
    )?;
    let data = root
        .get("data")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::api_error(-1, "容量响应缺少 data"))?;

    let total_bytes = val_i64(data, "totalQuota").unwrap_or(0);
    let used_bytes = val_i64(data, "used").unwrap_or(0);
    let used_detail = data.get("usedDetail");
    let drive_used_bytes = extract_used_detail_bytes(used_detail, "Drive");
    let gallery_img = extract_used_detail_bytes(used_detail, "GalleryImage");
    let gallery_used_bytes = if gallery_img > 0 {
        gallery_img
    } else {
        extract_used_detail_bytes(used_detail, "Gallery")
    };

    let e2ee_status = val_str(data, "e2eeStatus").or_else(|| val_str(&root, "e2eeStatus"));
    let quota_e2ee = is_e2ee_status_enabled(e2ee_status);
    let cached_e2ee = {
        let mut g = GALLERY_STATE.lock().unwrap_or_else(|e| e.into_inner());
        if quota_e2ee {
            g.e2ee_user_id = Some(cfg.user_id.clone());
            g.e2ee_enabled = true;
        }
        g.e2ee_enabled && g.e2ee_user_id.as_deref() == Some(cfg.user_id.as_str())
    };

    Ok((
        RustCloudQuota {
            total_bytes,
            used_bytes,
            drive_used_bytes,
            gallery_used_bytes,
            e2ee_enabled: quota_e2ee || cached_e2ee,
        },
        cookies,
    ))
}

pub fn gallery_list_children(
    cfg: &RustSessionConfig,
    parent_id: &str,
    page_no: i32,
    limit: i32,
    folders_only: bool,
) -> Result<(RustCloudListPage, RefreshedCookies), MiCloudError> {
    if page_no < 1 {
        return Err(MiCloudError::invalid_params("pageNo 必须 >= 1", 10008));
    }
    if limit < 1 {
        return Err(MiCloudError::invalid_params("limit 必须 >= 1", 10008));
    }
    let is_root = parent_id.is_empty() || parent_id == ROOT_FOLDER_ID;
    if !is_root {
        validate_cloud_id(parent_id, "parentId")?;
    }
    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    ensure_gallery_prepared(&active_cfg, &mut cookies)?;
    sync_active_token(&mut active_cfg, &cookies);

    let page_num = (page_no - 1).max(0);
    let page_size = limit.clamp(1, 100);

    if folders_only {
        if !is_root {
            return Ok((
                RustCloudListPage {
                    items: vec![],
                    has_more: false,
                    total_count: 0,
                },
                cookies,
            ));
        }
        let root = get_gallery_list_with_retry(
            &active_cfg,
            &["gallery", "user", "album", "list"],
            &[
                ("pageNum", page_num.to_string()),
                ("pageSize", page_size.to_string()),
                ("isShared", "false".to_string()),
                ("numOfThumbnails", "1".to_string()),
            ],
            &mut cookies,
        )?;
        let Some(data) = root.get("data").filter(|v| v.is_object()) else {
            return Ok((
                RustCloudListPage {
                    items: vec![],
                    has_more: false,
                    total_count: 0,
                },
                cookies,
            ));
        };
        let arr = data
            .get("albums")
            .or_else(|| data.get("list"))
            .and_then(Value::as_array);
        let items: Vec<RustCloudItem> = arr
            .map(|a| a.iter().filter_map(parse_gallery_album_item).collect())
            .unwrap_or_default();
        let has_more = !val_bool(data, "isLastPage").unwrap_or(true);
        let total_count = val_i64(data, "totalCount")
            .or_else(|| val_i64(data, "allCount"))
            .unwrap_or(items.len() as i64);
        return Ok((
            RustCloudListPage {
                items,
                has_more,
                total_count,
            },
            cookies,
        ));
    }

    let mut params = vec![
        ("pageNum", page_num.to_string()),
        ("pageSize", page_size.to_string()),
        ("isShared", "false".to_string()),
    ];
    if !is_root {
        params.push(("albumId", parent_id.to_string()));
    }

    let root = get_gallery_list_with_retry(
        &active_cfg,
        &["gallery", "user", "galleries"],
        &params,
        &mut cookies,
    )?;
    let Some(data) = root.get("data").filter(|v| v.is_object()) else {
        return Ok((
            RustCloudListPage {
                items: vec![],
                has_more: false,
                total_count: 0,
            },
            cookies,
        ));
    };
    let arr = data
        .get("galleries")
        .or_else(|| data.get("list"))
        .and_then(Value::as_array);
    let fallback_album = if is_root { CAMERA_ALBUM_ID } else { parent_id };
    let items: Vec<RustCloudItem> = arr
        .map(|a| {
            a.iter()
                .filter_map(|v| parse_gallery_media_item(v, fallback_album, &active_cfg.i_mi_base_url))
                .collect()
        })
        .unwrap_or_default();
    let has_more = !val_bool(data, "isLastPage").unwrap_or(true);
    let total_count = val_i64(data, "totalCount")
        .or_else(|| val_i64(data, "allCount"))
        .unwrap_or(items.len() as i64);

    Ok((
        RustCloudListPage {
            items,
            has_more,
            total_count,
        },
        cookies,
    ))
}

pub fn gallery_create_or_get_album(
    cfg: &RustSessionConfig,
    name: &str,
) -> Result<(String, RefreshedCookies), MiCloudError> {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return Err(MiCloudError::invalid_name("相册名称不能为空"));
    }
    if trimmed.eq_ignore_ascii_case(CAMERA_ALBUM_NAME) || trimmed == "相机" {
        return Ok((CAMERA_ALBUM_ID.to_string(), RefreshedCookies::default()));
    }
    if trimmed.eq_ignore_ascii_case("Screenshots")
        || trimmed.eq_ignore_ascii_case("snapshot")
        || trimmed == "截屏"
    {
        return Ok(("2".to_string(), RefreshedCookies::default()));
    }
    let sanitized = sanitize_file_name(trimmed);
    let mut active_cfg = cfg.clone();
    let (albums, mut cookies) = gallery_list_children(&active_cfg, ROOT_FOLDER_ID, 1, 100, true)?;
    sync_active_token(&mut active_cfg, &cookies);
    if let Some(found) = albums.items.into_iter().find(|a| {
        a.name.eq_ignore_ascii_case(trimmed) || a.name.eq_ignore_ascii_case(&sanitized)
    }) {
        return Ok((found.id, cookies));
    }

    let create_resp = execute_imi_post_form(
        &active_cfg,
        &["gallery", "album", "full"],
        &[("fileName", &sanitized)],
        &mut cookies,
    )?;
    let data = create_resp
        .get("data")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::api_error(-1, "创建云相册响应缺少 data"))?;
    let id = val_id(data, "id")
        .or_else(|| val_id(data, "albumId"))
        .or_else(|| data.get("content").and_then(|c| val_id(c, "id")))
        .or_else(|| data.get("content").and_then(|c| val_id(c, "albumId")))
        .ok_or_else(|| MiCloudError::api_error(-1, "创建云相册响应缺少相册 ID"))?;
    Ok((id, cookies))
}

fn gallery_resolve_download_spec_with_agent(
    agent: &'static ureq::Agent,
    cfg: &RustSessionConfig,
    file_id: &str,
) -> Result<(RustDownloadSpec, RefreshedCookies), MiCloudError> {
    validate_cloud_id(file_id, "fileId")?;
    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    let storage_resp = match execute_imi_get_json_with_agent(
        agent,
        &active_cfg,
        &["gallery", "storage"],
        &[
            ("id", file_id.to_string()),
            ("callBack", "cb".to_string()),
            ("ts", now_ms().to_string()),
        ],
        &mut cookies,
    ) {
        Ok(v) => v,
        Err(e) if e.kind == "API_ERROR" && e.code == 404 => {
            return Err(MiCloudError::not_found(format!("云相册文件不存在: {file_id}")));
        }
        Err(e) => return Err(e),
    };
    sync_active_token(&mut active_cfg, &cookies);

    let data = storage_resp
        .get("data")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::not_found(format!("未找到云相册文件存储信息: {file_id}")))?;
    let raw_storage_url = val_str(data, "url")
        .ok_or_else(|| MiCloudError::not_found(format!("云相册存储响应缺少 url: {file_id}")))?;

    let resolved_storage_url = if raw_storage_url.starts_with('/') {
        format!("{}{raw_storage_url}", active_cfg.i_mi_base_url.trim_end_matches('/'))
    } else {
        raw_storage_url.to_string()
    };
    validate_http_url(&resolved_storage_url, "云相册存储 URL")?;

    let is_mi_host = should_attach_mi_cookies(&resolved_storage_url, &active_cfg.i_mi_base_url);
    let cookie = cookie_header(&active_cfg);

    let raw_payload = match call_with_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
        execute_with_safe_redirects(
            agent,
            "GET",
            &resolved_storage_url,
            &[],
            if is_mi_host { Some(cookie.as_str()) } else { None },
            Some(&active_cfg.i_mi_base_url),
            SafeBody::None,
            fresh,
        )
    }) {
        Ok(r) => {
            if is_mi_host {
                cookies.merge(extract_cookies_from_response(&r, &active_cfg.i_mi_base_url));
            }
            r.into_string()
                .map_err(|e| MiCloudError::network_error(format!("读取下载地址失败: {e}")))?
        }
        Err(ureq::Error::Status(401, r)) if is_mi_host => {
            cookies.merge(extract_cookies_from_response(&r, &active_cfg.i_mi_base_url));
            return Err(MiCloudError::unauthorized("小米云会话已过期，请重新登录"));
        }
        Err(ureq::Error::Status(404, _)) => {
            return Err(MiCloudError::not_found(format!("云相册存储对象不存在: {file_id}")));
        }
        Err(ureq::Error::Status(code, _)) => {
            return Err(MiCloudError::storage_error(
                format!("获取云相册下载地址失败 (HTTP {code})"),
                code as i32,
            ));
        }
        Err(ureq::Error::Transport(t)) => {
            return Err(MiCloudError::network_error(format!(
                "网络请求失败: {}",
                sanitize_transport_error(&t)
            )));
        }
    };

    let payload = unwrap_jsonp_to_object(&raw_payload)?;
    let nested = payload.get("data").filter(|v| v.is_object());
    let download_url = val_str(&payload, "url")
        .or_else(|| nested.and_then(|d| val_str(d, "url")))
        .ok_or_else(|| MiCloudError::storage_error("云相册下载响应缺少 url", 50005))?
        .to_string();
    validate_http_url(&download_url, "云相册下载 URL")?;
    let meta = val_str(&payload, "meta")
        .or_else(|| nested.and_then(|d| val_str(d, "meta")))
        .map(str::to_string);
    let expire_at_ms = val_i64(&payload, "expireAt")
        .or_else(|| nested.and_then(|d| val_i64(d, "expireAt")))
        .or_else(|| val_i64(data, "expireAt"));

    Ok((
        RustDownloadSpec {
            url: download_url,
            post_form_meta: meta,
            expire_at_ms,
        },
        cookies,
    ))
}

pub fn gallery_resolve_download_spec(
    cfg: &RustSessionConfig,
    file_id: &str,
) -> Result<(RustDownloadSpec, RefreshedCookies), MiCloudError> {
    gallery_resolve_download_spec_with_agent(&HTTP_AGENT, cfg, file_id)
}

/// Fail-closed pre-release cloud verification using the 15s zero-idle-pool `VERIFY_HTTP_AGENT`:
/// 1. Resolves live download URL via `/gallery/storage`.
/// 2. Probes exact `remote_size_bytes` for BOTH GET specs (HEAD + `Range: bytes=0-0` fallback)
///    AND POST `meta` specs (`POST` + `Range: bytes=0-0`), refusing 0-byte or unverifiable objects.
pub fn gallery_verify_file(
    cfg: &RustSessionConfig,
    file_id: &str,
) -> Result<(RustVerifyGalleryResult, RefreshedCookies), MiCloudError> {
    let (spec, cookies) = gallery_resolve_download_spec_with_agent(&VERIFY_HTTP_AGENT, cfg, file_id)?;
    let remote_size = probe_download_spec_size(&VERIFY_HTTP_AGENT, &spec)?;
    Ok((
        RustVerifyGalleryResult {
            file_id: file_id.to_string(),
            download_url: spec.url,
            post_form_meta: spec.post_form_meta,
            remote_size_bytes: Some(remote_size),
            expire_at_ms: spec.expire_at_ms,
        },
        cookies,
    ))
}

fn parse_content_range_raw_total(header: &str) -> Option<i64> {
    // e.g. "bytes 0-0/3572144"
    let slash = header.rfind('/')?;
    let total_str = header[slash + 1..].trim();
    if total_str == "*" {
        return None;
    }
    total_str.parse::<i64>().ok()
}

fn extract_verified_range_response_size(r: &ureq::Response) -> Result<i64, MiCloudError> {
    if let Some(cr) = r.header("content-range") {
        if let Some(raw_total) = parse_content_range_raw_total(cr) {
            if raw_total <= 0 {
                return Err(MiCloudError::storage_error("云端原文件大小为 0 字节，已拦截", 50005));
            }
            return Ok(raw_total);
        }
    }
    if r.status() == 200 {
        if let Some(cl) = r
            .header("content-length")
            .and_then(|s| s.trim().parse::<i64>().ok())
        {
            if cl <= 0 {
                return Err(MiCloudError::storage_error("云端原文件大小为 0 字节，已拦截", 50005));
            }
            return Ok(cl);
        }
    }
    Err(MiCloudError::storage_error(
        "无法确认云端原文件真实大小，已拦截释放本地",
        50005,
    ))
}

fn probe_download_spec_size(agent: &'static ureq::Agent, spec: &RustDownloadSpec) -> Result<i64, MiCloudError> {
    validate_http_url(&spec.url, "云端下载节点 URL")?;

    if let Some(ref meta) = spec.post_form_meta {
        let form = [("meta", meta.as_str())];
        let resp = call_with_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
            execute_with_safe_redirects(
                agent,
                "POST",
                &spec.url,
                &[("Range", "bytes=0-0")],
                None,
                None,
                SafeBody::Form(&form),
                fresh,
            )
        });
        return match resp {
            Ok(r) => extract_verified_range_response_size(&r),
            Err(ureq::Error::Status(404 | 410, _)) => {
                Err(MiCloudError::not_found("云端原文件已不存在 (HTTP 404)"))
            }
            Err(ureq::Error::Status(416, _)) => Err(MiCloudError::storage_error(
                "云端原文件可能为 0 字节或已损坏 (HTTP 416)",
                416,
            )),
            Err(ureq::Error::Status(code, _)) => Err(MiCloudError::storage_error(
                format!("云端存储节点校验异常 (HTTP {code})"),
                code as i32,
            )),
            Err(ureq::Error::Transport(t)) => Err(MiCloudError::network_error(format!(
                "云端存储校验网络异常: {}",
                sanitize_transport_error(&t)
            ))),
        };
    }

    let head_resp = call_with_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
        execute_with_safe_redirects(
            agent,
            "HEAD",
            &spec.url,
            &[],
            None,
            None,
            SafeBody::None,
            fresh,
        )
    });
    match head_resp {
        Ok(r) => {
            if let Some(cl) = r
                .header("content-length")
                .and_then(|s| s.trim().parse::<i64>().ok())
            {
                if cl <= 0 {
                    return Err(MiCloudError::storage_error(
                        "云端原文件大小为 0 字节，已拦截",
                        50005,
                    ));
                }
                return Ok(cl);
            }
        }
        Err(ureq::Error::Status(404 | 410, _)) => {
            return Err(MiCloudError::not_found("云端原文件已不存在 (HTTP 404)"));
        }
        Err(ureq::Error::Status(403 | 405 | 501, _)) => {
            // Fall through to Range: bytes=0-0 GET probe (many signed KSS/OSS URLs are GET-signed only).
        }
        Err(ureq::Error::Status(code, _)) => {
            return Err(MiCloudError::storage_error(
                format!("云端存储节点校验异常 (HTTP {code})"),
                code as i32,
            ));
        }
        Err(ureq::Error::Transport(t)) => {
            return Err(MiCloudError::network_error(format!(
                "云端存储校验网络异常: {}",
                sanitize_transport_error(&t)
            )));
        }
    }

    let range_resp = call_with_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
        execute_with_safe_redirects(
            agent,
            "GET",
            &spec.url,
            &[("Range", "bytes=0-0")],
            None,
            None,
            SafeBody::None,
            fresh,
        )
    });
    match range_resp {
        Ok(r) => extract_verified_range_response_size(&r),
        Err(ureq::Error::Status(404 | 410, _)) => {
            Err(MiCloudError::not_found("云端原文件已不存在 (HTTP 404)"))
        }
        Err(ureq::Error::Status(416, _)) => Err(MiCloudError::storage_error(
            "云端原文件可能为 0 字节或已损坏 (HTTP 416)",
            416,
        )),
        Err(ureq::Error::Status(code, _)) => Err(MiCloudError::storage_error(
            format!("云端存储节点校验异常 (HTTP {code})"),
            code as i32,
        )),
        Err(ureq::Error::Transport(t)) => Err(MiCloudError::network_error(format!(
            "云端存储校验网络异常: {}",
            sanitize_transport_error(&t)
        ))),
    }
}

pub fn download_spec_to_file<P: AsRef<Path>>(
    spec: &RustDownloadSpec,
    dest_path: P,
) -> Result<RustDownloadFileResult, MiCloudError> {
    let resp = call_storage_download_spec(spec)?;
    let dest = dest_path.as_ref();
    if let Some(parent) = dest.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let file = File::create(dest)
        .map_err(|e| MiCloudError::storage_error(format!("无法创建目标文件: {e}"), 50005))?;
    let mut writer = BufWriter::with_capacity(DOWNLOAD_BUF_SIZE, file);
    let mut reader = resp.into_reader();
    let mut hasher = RingContext::new(&SHA1_FOR_LEGACY_USE_ONLY);
    let mut buf = vec![0u8; DOWNLOAD_BUF_SIZE];
    let mut total = 0u64;

    loop {
        let n = match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => n,
            Err(ref e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(MiCloudError::network_error(format!("下载数据流中断: {e}"))),
        };
        writer
            .write_all(&buf[..n])
            .map_err(|e| MiCloudError::storage_error(format!("写入下载文件失败: {e}"), 50005))?;
        hasher.update(&buf[..n]);
        total += n as u64;
    }
    writer
        .flush()
        .map_err(|e| MiCloudError::storage_error(format!("刷盘失败: {e}"), 50005))?;

    let digest = hasher.finish();
    Ok(RustDownloadFileResult {
        bytes_written: total,
        sha1: to_lower_hex(digest.as_ref()),
    })
}

pub fn download_spec_to_bytes(spec: &RustDownloadSpec) -> Result<Vec<u8>, MiCloudError> {
    let resp = call_storage_download_spec(spec)?;
    read_to_end_capped(resp.into_reader(), MAX_IN_MEMORY_DOWNLOAD_BYTES, "读取下载内容失败")
}

fn call_storage_download_spec(spec: &RustDownloadSpec) -> Result<ureq::Response, MiCloudError> {
    validate_http_url(&spec.url, "文件下载 URL")?;
    let call_res = call_with_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
        if let Some(ref meta) = spec.post_form_meta {
            let form = [("meta", meta.as_str())];
            execute_with_safe_redirects(
                &HTTP_AGENT,
                "POST",
                &spec.url,
                &[],
                None,
                None,
                SafeBody::Form(&form),
                fresh,
            )
        } else {
            execute_with_safe_redirects(
                &HTTP_AGENT,
                "GET",
                &spec.url,
                &[],
                None,
                None,
                SafeBody::None,
                fresh,
            )
        }
    });
    match call_res {
        Ok(r) => Ok(r),
        Err(ureq::Error::Status(code, _)) => Err(MiCloudError::storage_error(
            format!("文件下载失败 (HTTP {code})"),
            code as i32,
        )),
        Err(ureq::Error::Transport(t)) => Err(MiCloudError::network_error(format!(
            "文件下载网络失败: {}",
            sanitize_transport_error(&t)
        ))),
    }
}

pub fn download_thumbnail_url(
    cfg: &RustSessionConfig,
    url: &str,
) -> Result<(Vec<u8>, RefreshedCookies), MiCloudError> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return Err(MiCloudError::invalid_params("缩略图 URL 不能为空", 10016));
    }
    // Byte-safe prefix check (never byte-slice UTF-8 `&str` directly!).
    if trimmed.as_bytes().len() > 5 && trimmed.as_bytes()[..5].eq_ignore_ascii_case(b"data:") {
        let comma = trimmed
            .find(',')
            .ok_or_else(|| MiCloudError::invalid_params("非法 data URI 缩略图", 10008))?;
        let payload: String = trimmed[comma + 1..]
            .chars()
            .filter(|c| !c.is_whitespace())
            .collect();
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(payload.as_bytes())
            .map_err(|e| MiCloudError::invalid_params(format!("解码 data URI 失败: {e}"), 10008))?;
        return Ok((bytes, RefreshedCookies::default()));
    }

    let resolved = if trimmed.starts_with('/') {
        format!("{}{trimmed}", cfg.i_mi_base_url.trim_end_matches('/'))
    } else {
        trimmed.to_string()
    };
    validate_http_url(&resolved, "缩略图 URL")?;

    let mut cookies = RefreshedCookies::default();
    if should_attach_mi_cookies(&resolved, &cfg.i_mi_base_url) {
        return fetch_binary_authenticated(cfg, &resolved, &mut cookies);
    }

    // Signed third-party CDN URL: NEVER attach i.mi.com cookies even on HTTP 401/403!
    let resp = call_with_transport_retry(2, |fresh| {
        execute_with_safe_redirects(
            &VERIFY_HTTP_AGENT,
            "GET",
            &resolved,
            &[],
            None,
            None,
            SafeBody::None,
            fresh,
        )
    });
    match resp {
        Ok(r) => {
            let buf = read_to_end_capped(r.into_reader(), MAX_THUMBNAIL_BYTES, "读取缩略图失败")?;
            Ok((buf, cookies))
        }
        Err(ureq::Error::Status(code, _)) => Err(MiCloudError::api_error(
            code as i32,
            format!("下载缩略图失败 (HTTP {code})"),
        )),
        Err(ureq::Error::Transport(t)) => Err(MiCloudError::network_error(format!(
            "缩略图网络失败: {}",
            sanitize_transport_error(&t)
        ))),
    }
}

/// Streams a thumbnail directly to `dest_path` returning `(RustDownloadFileResult, RefreshedCookies)`
/// so Kotlin preserves rolling `Set-Cookie` renewals and handles 401 refresh without double-allocating
/// large byte arrays across JNI.
pub fn download_thumbnail_to_file<P: AsRef<Path>>(
    cfg: &RustSessionConfig,
    url: &str,
    dest_path: P,
) -> Result<(RustDownloadFileResult, RefreshedCookies), MiCloudError> {
    let (bytes, cookies) = download_thumbnail_url(cfg, url)?;
    if bytes.is_empty() {
        return Err(MiCloudError::api_error(-1, "缩略图返回内容为空"));
    }
    let dest = dest_path.as_ref();
    if let Some(parent) = dest.parent() {
        let _ = fs::create_dir_all(parent);
    }
    fs::write(dest, &bytes)
        .map_err(|e| MiCloudError::storage_error(format!("写入缩略图缓存失败: {e}"), 50005))?;
    let mut ctx = RingContext::new(&SHA1_FOR_LEGACY_USE_ONLY);
    ctx.update(&bytes);
    let digest = ctx.finish();
    Ok((
        RustDownloadFileResult {
            bytes_written: bytes.len() as u64,
            sha1: to_lower_hex(digest.as_ref()),
        },
        cookies,
    ))
}

fn fetch_binary_authenticated(
    cfg: &RustSessionConfig,
    url: &str,
    cookies: &mut RefreshedCookies,
) -> Result<(Vec<u8>, RefreshedCookies), MiCloudError> {
    let cookie = cookie_header(cfg);
    let resp = call_with_transport_retry(2, |fresh| {
        execute_with_safe_redirects(
            &VERIFY_HTTP_AGENT,
            "GET",
            url,
            &[],
            Some(&cookie),
            Some(&cfg.i_mi_base_url),
            SafeBody::None,
            fresh,
        )
    });
    match resp {
        Ok(r) => {
            cookies.merge(extract_cookies_from_response(&r, &cfg.i_mi_base_url));
            let buf = read_to_end_capped(r.into_reader(), MAX_THUMBNAIL_BYTES, "读取缩略图失败")?;
            Ok((buf, cookies.clone()))
        }
        Err(ureq::Error::Status(401, r)) => {
            cookies.merge(extract_cookies_from_response(&r, &cfg.i_mi_base_url));
            Err(MiCloudError::unauthorized("小米云会话已过期，请重新登录"))
        }
        Err(ureq::Error::Status(code, _)) => Err(MiCloudError::api_error(
            code as i32,
            format!("下载缩略图失败 (HTTP {code})"),
        )),
        Err(ureq::Error::Transport(t)) => Err(MiCloudError::network_error(format!(
            "缩略图网络失败: {}",
            sanitize_transport_error(&t)
        ))),
    }
}

fn verify_upload_pinning(
    summary: &FileHashSummary,
    expected_size_bytes: Option<u64>,
    expected_sha1: Option<&str>,
) -> Result<(), MiCloudError> {
    if let Some(exp_size) = expected_size_bytes.filter(|&s| s > 0) {
        if summary.total_size != exp_size {
            return Err(MiCloudError::storage_error(
                format!(
                    "待上传文件大小与预期不一致 (预期 {} 字节，实际 {} 字节)，已拦截上传",
                    exp_size, summary.total_size
                ),
                50005,
            ));
        }
    }
    if let Some(exp_sha1) = expected_sha1.map(str::trim).filter(|s| !s.is_empty()) {
        if !summary.whole_sha1.eq_ignore_ascii_case(exp_sha1) {
            return Err(MiCloudError::storage_error(
                "待上传文件 SHA-1 指纹与预期不一致，已拦截上传",
                50005,
            ));
        }
    }
    Ok(())
}

/// Validates Gallery Step 1 `/gallery/user/full` response.
/// Never treats missing `kss` as rapid-upload unless `fileExists`/`existed`/`exists` is EXPLICITLY `true`
/// (prevents silent fake-backup when server omits `kss` due to quota or server error).
/// Also verifies rapid-dedup `content` SHA-1 / size match the local original file when provided.
fn parse_gallery_create_upload_response<'a>(
    create_resp: &'a Value,
    local_sha1: &str,
    local_size: u64,
) -> Result<(String, bool, Option<&'a Value>), MiCloudError> {
    let create_data = create_resp
        .get("data")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::storage_error("云相册创建上传响应缺少 data", 50005))?;
    let fid = create_data
        .get("content")
        .and_then(|c| val_id(c, "id"))
        .or_else(|| val_id(create_data, "id"))
        .or_else(|| val_id(create_data, "fileId"))
        .ok_or_else(|| MiCloudError::storage_error("云相册创建上传响应缺少文件 ID", 50005))?;

    let kss_obj = create_data.get("kss").filter(|v| v.is_object());
    let explicit_exists = val_bool(create_data, "fileExists")
        .or_else(|| val_bool(create_data, "existed"))
        .or_else(|| val_bool(create_data, "exists"));

    if explicit_exists == Some(true) {
        if let Some(content) = create_data.get("content").filter(|v| v.is_object()) {
            if let Some(status) = val_str(content, "status") {
                if matches!(
                    status.to_ascii_lowercase().as_str(),
                    "deleted" | "purged" | "trash"
                ) {
                    return Err(MiCloudError::storage_error(
                        format!("云相册秒传返回异常状态 (status={status})，已拦截"),
                        50005,
                    ));
                }
            }
            if let Some(remote_sha1) = val_str(content, "sha1")
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                if !remote_sha1.eq_ignore_ascii_case(local_sha1) {
                    return Err(MiCloudError::storage_error(
                        "云端秒传返回文件指纹与本地原件不一致，已拦截",
                        50005,
                    ));
                }
            }
            if let Some(remote_size) = val_i64(content, "size").filter(|&s| s > 0) {
                if (remote_size as u64) != local_size {
                    return Err(MiCloudError::storage_error(
                        "云端秒传返回文件指纹与本地原件不一致，已拦截",
                        50005,
                    ));
                }
            }
        }
        return Ok((fid, true, None));
    }

    let kss = kss_obj.ok_or_else(|| {
        MiCloudError::storage_error(
            "云相册未返回有效上传凭证 (kss) 且未确认秒传，为防假备份已中止",
            50005,
        )
    })?;
    Ok((fid, false, Some(kss)))
}

/// Validates Gallery Step 3 `/gallery/user/full/{fid}/storage` commit response.
fn validate_gallery_commit_response(
    commit_resp: &Value,
    fallback_fid: String,
) -> Result<String, MiCloudError> {
    if let Some(data) = commit_resp.get("data").filter(|v| v.is_object()) {
        if let Some(stat) = data.get("kss").and_then(|k| val_str(k, "stat")) {
            if !stat.eq_ignore_ascii_case("OK") {
                return Err(MiCloudError::storage_error(
                    format!("云相册提交上传失败: kss.stat={stat}"),
                    50005,
                ));
            }
        }
        if let Some(canonical_id) = data
            .get("content")
            .and_then(|c| val_id(c, "id"))
            .or_else(|| val_id(data, "id"))
            .or_else(|| val_id(data, "fileId"))
        {
            return Ok(canonical_id);
        }
    }
    Ok(fallback_fid)
}

pub fn gallery_upload_file<P: AsRef<Path>>(
    cfg: &RustSessionConfig,
    parent_id: &str,
    file_name: &str,
    mime_type: &str,
    local_create_time_ms: i64,
    local_modify_time_ms: i64,
    source_path: P,
    expected_size_bytes: Option<u64>,
    expected_sha1: Option<&str>,
) -> Result<(RustUploadResult, RefreshedCookies), MiCloudError> {
    let path = source_path.as_ref();
    if let SlimDetectResult::Found(_) = exif_parser::detect_slim_sha1_path_tristate(path) {
        return Err(MiCloudError::invalid_params(
            "检测到小米云端缩略图，已拦截上传以防顶包或重复备份",
            10008,
        ));
    }
    let meta = fs::metadata(path)
        .map_err(|e| MiCloudError::invalid_params(format!("无法读取待上传文件: {e}"), 10008))?;
    let size_bytes = meta.len();
    if size_bytes == 0 {
        return Err(MiCloudError::invalid_params("小米云相册不支持上传 0 字节空文件", 10008));
    }
    if size_bytes > MAX_SINGLE_FILE_BYTES {
        return Err(MiCloudError::file_too_large());
    }
    if !parent_id.is_empty() && parent_id != ROOT_FOLDER_ID {
        validate_cloud_id(parent_id, "parentId")?;
    }

    let safe_name = sanitize_file_name(file_name);
    let summary = compute_kss_hashes_path(path, KSS_BLOCK_SIZE)
        .map_err(|e| MiCloudError::storage_error(format!("计算文件哈希失败: {e}"), 50005))?;
    if summary.total_size == 0 {
        return Err(MiCloudError::invalid_params("小米云相册不支持上传 0 字节空文件", 10008));
    }
    if summary.total_size > MAX_SINGLE_FILE_BYTES {
        return Err(MiCloudError::file_too_large());
    }
    verify_upload_pinning(&summary, expected_size_bytes, expected_sha1)?;

    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    ensure_gallery_prepared(&active_cfg, &mut cookies)?;
    sync_active_token(&mut active_cfg, &cookies);

    let group_id = if parent_id.is_empty() || parent_id == ROOT_FOLDER_ID {
        CAMERA_ALBUM_ID
    } else {
        parent_id
    };
    let is_video = mime_type.to_ascii_lowercase().starts_with("video/");
    let media_type = if is_video { "video" } else { "image" };
    let effective_mime = if mime_type.trim().is_empty() {
        if is_video { "video/mp4" } else { "image/jpeg" }
    } else {
        mime_type
    };
    let title = safe_name
        .rfind('.')
        .filter(|&i| i > 0)
        .map(|i| &safe_name[..i])
        .unwrap_or(&safe_name);

    let block_infos: Vec<Value> = summary
        .blocks
        .iter()
        .map(|b| json!({ "sha1": b.sha1, "md5": b.md5, "size": b.size }))
        .collect();

    let create_payload = json!({
        "content": {
            "type": media_type,
            "groupId": group_id,
            "mimeType": effective_mime,
            "fileName": safe_name,
            "title": title,
            "sha1": summary.whole_sha1,
            "size": summary.total_size,
            "dateTaken": local_create_time_ms,
            "dateModified": local_modify_time_ms,
        },
        "block_infos": block_infos,
    })
    .to_string();

    let create_resp = execute_imi_post_form(
        &active_cfg,
        &["gallery", "user", "full"],
        &[("data", &create_payload), ("withThumbnail", "true")],
        &mut cookies,
    )?;
    sync_active_token(&mut active_cfg, &cookies);

    let (fid, rapid, kss_opt) =
        parse_gallery_create_upload_response(&create_resp, &summary.whole_sha1, summary.total_size)?;
    if rapid {
        return Ok((
            RustUploadResult {
                file_id: fid,
                rapid_uploaded: true,
                sha1: summary.whole_sha1,
                size_bytes: summary.total_size as i64,
            },
            cookies,
        ));
    }

    let kss = kss_opt.unwrap();
    let commit_metas = upload_kss_blocks_from_file(path, &summary.blocks, kss)?;

    let mut merged_kss = kss.clone();
    let commit_arr: Vec<Value> = commit_metas
        .into_iter()
        .map(|cm| json!({ "commit_meta": cm }))
        .collect();
    if let Value::Object(ref mut map) = merged_kss {
        map.insert("commit_metas".to_string(), Value::Array(commit_arr));
    }
    let commit_data = json!({ "kss": merged_kss }).to_string();

    let commit_resp = execute_imi_post_form(
        &active_cfg,
        &["gallery", "user", "full", &fid, "storage"],
        &[("data", &commit_data)],
        &mut cookies,
    )?;
    let final_fid = validate_gallery_commit_response(&commit_resp, fid)?;

    Ok((
        RustUploadResult {
            file_id: final_fid,
            rapid_uploaded: false,
            sha1: summary.whole_sha1,
            size_bytes: summary.total_size as i64,
        },
        cookies,
    ))
}

/// Zero-copy Gallery upload reading directly from an Android `ParcelFileDescriptor` fd via `pread64`
/// (eliminates multi-GB staging copy into `cacheDir/rust_upload_stage/`).
pub fn gallery_upload_raw_fd(
    cfg: &RustSessionConfig,
    parent_id: &str,
    file_name: &str,
    mime_type: &str,
    local_create_time_ms: i64,
    local_modify_time_ms: i64,
    raw_fd: i32,
    expected_size_bytes: Option<u64>,
    expected_sha1: Option<&str>,
) -> Result<(RustUploadResult, RefreshedCookies), MiCloudError> {
    if let SlimDetectResult::Found(_) = exif_parser::detect_slim_sha1_raw_fd_tristate(raw_fd) {
        return Err(MiCloudError::invalid_params(
            "检测到小米云端缩略图，已拦截上传以防顶包或重复备份",
            10008,
        ));
    }
    let summary = compute_kss_hashes_raw_fd(raw_fd, KSS_BLOCK_SIZE)
        .map_err(|e| MiCloudError::storage_error(format!("计算文件哈希失败: {e}"), 50005))?;
    if summary.total_size == 0 {
        return Err(MiCloudError::invalid_params("小米云相册不支持上传 0 字节空文件", 10008));
    }
    if summary.total_size > MAX_SINGLE_FILE_BYTES {
        return Err(MiCloudError::file_too_large());
    }
    if !parent_id.is_empty() && parent_id != ROOT_FOLDER_ID {
        validate_cloud_id(parent_id, "parentId")?;
    }
    verify_upload_pinning(&summary, expected_size_bytes, expected_sha1)?;

    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    ensure_gallery_prepared(&active_cfg, &mut cookies)?;
    sync_active_token(&mut active_cfg, &cookies);

    let safe_name = sanitize_file_name(file_name);
    let group_id = if parent_id.is_empty() || parent_id == ROOT_FOLDER_ID {
        CAMERA_ALBUM_ID
    } else {
        parent_id
    };
    let is_video = mime_type.to_ascii_lowercase().starts_with("video/");
    let media_type = if is_video { "video" } else { "image" };
    let effective_mime = if mime_type.trim().is_empty() {
        if is_video { "video/mp4" } else { "image/jpeg" }
    } else {
        mime_type
    };
    let title = safe_name
        .rfind('.')
        .filter(|&i| i > 0)
        .map(|i| &safe_name[..i])
        .unwrap_or(&safe_name);

    let block_infos: Vec<Value> = summary
        .blocks
        .iter()
        .map(|b| json!({ "sha1": b.sha1, "md5": b.md5, "size": b.size }))
        .collect();

    let create_payload = json!({
        "content": {
            "type": media_type,
            "groupId": group_id,
            "mimeType": effective_mime,
            "fileName": safe_name,
            "title": title,
            "sha1": summary.whole_sha1,
            "size": summary.total_size,
            "dateTaken": local_create_time_ms,
            "dateModified": local_modify_time_ms,
        },
        "block_infos": block_infos,
    })
    .to_string();

    let create_resp = execute_imi_post_form(
        &active_cfg,
        &["gallery", "user", "full"],
        &[("data", &create_payload), ("withThumbnail", "true")],
        &mut cookies,
    )?;
    sync_active_token(&mut active_cfg, &cookies);

    let (fid, rapid, kss_opt) =
        parse_gallery_create_upload_response(&create_resp, &summary.whole_sha1, summary.total_size)?;
    if rapid {
        return Ok((
            RustUploadResult {
                file_id: fid,
                rapid_uploaded: true,
                sha1: summary.whole_sha1,
                size_bytes: summary.total_size as i64,
            },
            cookies,
        ));
    }

    let kss = kss_opt.unwrap();
    let reader = PreadReader::from_raw_fd(raw_fd)
        .map_err(|e| MiCloudError::storage_error(format!("复用上传 fd 失败: {e}"), 50005))?;
    let commit_metas = upload_kss_blocks_from_pread(&reader, &summary.blocks, kss)?;

    let mut merged_kss = kss.clone();
    let commit_arr: Vec<Value> = commit_metas
        .into_iter()
        .map(|cm| json!({ "commit_meta": cm }))
        .collect();
    if let Value::Object(ref mut map) = merged_kss {
        map.insert("commit_metas".to_string(), Value::Array(commit_arr));
    }
    let commit_data = json!({ "kss": merged_kss }).to_string();

    let commit_resp = execute_imi_post_form(
        &active_cfg,
        &["gallery", "user", "full", &fid, "storage"],
        &[("data", &commit_data)],
        &mut cookies,
    )?;
    let final_fid = validate_gallery_commit_response(&commit_resp, fid)?;

    Ok((
        RustUploadResult {
            file_id: final_fid,
            rapid_uploaded: false,
            sha1: summary.whole_sha1,
            size_bytes: summary.total_size as i64,
        },
        cookies,
    ))
}

fn is_already_deleted_error(err: &MiCloudError) -> bool {
    if err.kind == "NOT_FOUND" || err.code == 404 || err.code == 11002 {
        return true;
    }
    let lower = err.message.to_ascii_lowercase();
    lower.contains("status is not custom") || lower.contains("已移入回收站") || lower.contains("已被移入回收站")
}

pub fn gallery_delete_items(
    cfg: &RustSessionConfig,
    targets: &[RustDeleteTarget],
) -> Result<(RustBatchOpResult, RefreshedCookies), MiCloudError> {
    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    let mut succeeded = Vec::new();
    let mut failures = Vec::new();

    for t in targets {
        if let Err(e) = validate_cloud_id(&t.id, "id") {
            failures.push(RustBatchFailure {
                record_id: t.id.clone(),
                err_code: e.code,
                message: Some(e.message),
            });
            continue;
        }
        match execute_imi_post_form(
            &active_cfg,
            &["gallery", "info", "delete"],
            &[("id", &t.id)],
            &mut cookies,
        ) {
            Ok(_) => {
                sync_active_token(&mut active_cfg, &cookies);
                succeeded.push(t.id.clone());
            }
            Err(e) if e.kind == "UNAUTHORIZED" => return Err(e),
            Err(e) if is_already_deleted_error(&e) => {
                sync_active_token(&mut active_cfg, &cookies);
                // Idempotent success: item is already deleted or in Xiaomi Cloud trash.
                succeeded.push(t.id.clone());
            }
            Err(e) => {
                sync_active_token(&mut active_cfg, &cookies);
                failures.push(RustBatchFailure {
                    record_id: t.id.clone(),
                    err_code: e.code,
                    message: Some(e.message),
                });
            }
        }
    }

    Ok((
        RustBatchOpResult {
            succeeded_ids: succeeded,
            failures,
        },
        cookies,
    ))
}

// =============================================================================
// Xiaomi Cloud Drive Operations (`i.mi.com/drive/v2/*`)
// =============================================================================

pub fn drive_list_children(
    cfg: &RustSessionConfig,
    parent_id: &str,
    page_no: i32,
    limit: i32,
    folders_only: bool,
) -> Result<(RustCloudListPage, RefreshedCookies), MiCloudError> {
    validate_cloud_id(parent_id, "parentId")?;
    if page_no < 1 {
        return Err(MiCloudError::invalid_params("pageNo 必须 >= 1", 10008));
    }
    if limit < 1 {
        return Err(MiCloudError::invalid_params("limit 必须 >= 1", 10008));
    }
    let mut cookies = RefreshedCookies::default();
    let root = execute_imi_get_json(
        cfg,
        &["drive", "v2", "user", "folders", "children"],
        &[
            ("parentId", parent_id.to_string()),
            ("pageNo", page_no.to_string()),
            ("limit", limit.to_string()),
            ("type", if folders_only { "folder" } else { "" }.to_string()),
            ("order", "SERVICE_TIME".to_string()),
            ("reverse", "true".to_string()),
        ],
        &mut cookies,
    )?;
    let Some(data) = root.get("data").filter(|v| v.is_object()) else {
        return Ok((
            RustCloudListPage {
                items: vec![],
                has_more: false,
                total_count: 0,
            },
            cookies,
        ));
    };
    let items: Vec<RustCloudItem> = data
        .get("records")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .map(|obj| parse_drive_cloud_item(obj, parent_id))
                .collect()
        })
        .unwrap_or_default();
    let has_more = val_bool(data, "hasMore").unwrap_or(false);
    let total_count = val_i64(data, "allCount").unwrap_or(items.len() as i64);
    Ok((
        RustCloudListPage {
            items,
            has_more,
            total_count,
        },
        cookies,
    ))
}

pub fn drive_create_folder(
    cfg: &RustSessionConfig,
    parent_id: &str,
    name: &str,
) -> Result<(String, RefreshedCookies), MiCloudError> {
    validate_cloud_id(parent_id, "parentId")?;
    validate_drive_name(name)?;
    let mut cookies = RefreshedCookies::default();
    let root = execute_imi_post_form(
        cfg,
        &["drive", "v2", "user", "folders", "create"],
        &[("name", name), ("parentId", parent_id)],
        &mut cookies,
    )?;
    let id = root
        .get("data")
        .and_then(|d| val_id(d, "id"))
        .ok_or_else(|| MiCloudError::api_error(-1, "创建目录响应缺少目录 ID"))?;
    Ok((id, cookies))
}

fn is_drive_record_deleted(data: &Value) -> bool {
    if val_bool(data, "deleted") == Some(true)
        || val_bool(data, "isDeleted") == Some(true)
        || val_bool(data, "inTrash") == Some(true)
        || val_bool(data, "trashed") == Some(true)
    {
        return true;
    }
    if let Some(status) = val_str(data, "status") {
        if matches!(
            status.to_ascii_lowercase().as_str(),
            "deleted" | "trash" | "trashed" | "purged" | "recycled"
        ) {
            return true;
        }
    }
    false
}

/// Validates Xiaomi Drive `files/create` rapid-dedup (`exists == true`) payload across
/// top-level `data` as well as optional nested `fileInfo` / `record` objects:
/// - Rejects deleted/trashed/purged records
/// - Rejects mismatched non-empty `sha1` (case-insensitive) or mismatched positive `size`
fn validate_drive_rapid_dedup_response(
    create_data: &Value,
    local_sha1: &str,
    local_size: u64,
) -> Result<String, MiCloudError> {
    let file_info = create_data.get("fileInfo").filter(|v| v.is_object());
    let record = create_data.get("record").filter(|v| v.is_object());
    let existing_id = val_id(create_data, "id")
        .or_else(|| file_info.and_then(|o| val_id(o, "id")))
        .or_else(|| record.and_then(|o| val_id(o, "id")))
        .ok_or_else(|| MiCloudError::storage_error("秒传响应缺少文件 ID", 50005))?;

    for obj in [Some(create_data), file_info, record].into_iter().flatten() {
        if is_drive_record_deleted(obj) {
            return Err(MiCloudError::storage_error(
                "云盘秒传返回记录状态或指纹与本地原件不一致，已拦截",
                50005,
            ));
        }
        if let Some(remote_sha1) = val_str(obj, "sha1")
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            if !remote_sha1.eq_ignore_ascii_case(local_sha1) {
                return Err(MiCloudError::storage_error(
                    "云盘秒传返回记录状态或指纹与本地原件不一致，已拦截",
                    50005,
                ));
            }
        }
        if let Some(remote_size) = val_i64(obj, "size").filter(|&s| s > 0) {
            if (remote_size as u64) != local_size {
                return Err(MiCloudError::storage_error(
                    "云盘秒传返回记录状态或指纹与本地原件不一致，已拦截",
                    50005,
                ));
            }
        }
    }

    Ok(existing_id)
}

pub fn drive_get_file_detail(
    cfg: &RustSessionConfig,
    file_id: &str,
) -> Result<(Option<RustFileDetailResult>, RefreshedCookies), MiCloudError> {
    validate_cloud_id(file_id, "fileId")?;
    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    let root = match execute_imi_get_json(
        &active_cfg,
        &["drive", "v2", "user", "files", file_id],
        &[],
        &mut cookies,
    ) {
        Ok(v) => v,
        Err(e) if e.kind == "NOT_FOUND" => return Ok((None, cookies)),
        Err(e) => return Err(e),
    };
    sync_active_token(&mut active_cfg, &cookies);

    let Some(data) = root.get("data").filter(|v| v.is_object()) else {
        return Ok((None, cookies));
    };
    if val_id(data, "id").is_none() || is_drive_record_deleted(data) {
        return Ok((None, cookies));
    }
    let item = parse_drive_cloud_item(data, ROOT_FOLDER_ID);
    if item.wire_type != "folder" && item.size_bytes <= 0 {
        return Err(MiCloudError::storage_error(
            "云盘文件记录异常（体积为 0 字节），已拦截",
            50005,
        ));
    }
    let storage = data.get("storage").filter(|v| v.is_object());
    let spec = if let Some(url) = storage.and_then(|s| val_str(s, "downloadUrl")) {
        validate_http_url(url, "云盘下载 URL")?;
        RustDownloadSpec {
            url: url.to_string(),
            post_form_meta: None,
            expire_at_ms: storage.and_then(|s| val_i64(s, "expireAt")),
        }
    } else {
        let (fallback, ck2) = drive_resolve_download_spec(&active_cfg, file_id, true)?;
        cookies.merge(ck2);
        fallback
    };
    Ok((Some(RustFileDetailResult { item, spec }), cookies))
}

pub fn drive_resolve_download_spec(
    cfg: &RustSessionConfig,
    file_id: &str,
    prefer_post_fallback: bool,
) -> Result<(RustDownloadSpec, RefreshedCookies), MiCloudError> {
    validate_cloud_id(file_id, "fileId")?;
    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    if !prefer_post_fallback {
        let detail = execute_imi_get_json(
            &active_cfg,
            &["drive", "v2", "user", "files", file_id],
            &[],
            &mut cookies,
        )?;
        sync_active_token(&mut active_cfg, &cookies);
        let storage = detail
            .get("data")
            .and_then(|d| d.get("storage"))
            .filter(|v| v.is_object());
        if let Some(url) = storage.and_then(|s| val_str(s, "downloadUrl")) {
            validate_http_url(url, "云盘下载 URL")?;
            return Ok((
                RustDownloadSpec {
                    url: url.to_string(),
                    post_form_meta: None,
                    expire_at_ms: storage.and_then(|s| val_i64(s, "expireAt")),
                },
                cookies,
            ));
        }
    }

    let ids_json = serde_json::to_string(&[file_id]).unwrap_or_else(|_| format!("[\"{file_id}\"]"));
    let dl_resp = execute_imi_get_json(
        &active_cfg,
        &["drive", "v2", "user", "files", "download"],
        &[
            ("ids", ids_json),
            ("jsonpCallback", "miCb".to_string()),
        ],
        &mut cookies,
    )?;
    let first = dl_resp
        .get("data")
        .and_then(|d| d.get("downLoads").or_else(|| d.get("downloads")))
        .and_then(Value::as_array)
        .and_then(|a| a.first())
        .ok_or_else(|| MiCloudError::not_found(format!("未找到文件下载信息: {file_id}")))?;

    let jsonp_url = val_str(first, "jsonpUrl")
        .ok_or_else(|| MiCloudError::storage_error("下载响应缺少 jsonpUrl", 50005))?;
    validate_http_url(jsonp_url, "JSONP URL")?;
    let expire_at_ms = val_i64(first, "expireAt");

    let raw_jsonp = match call_with_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
        execute_with_safe_redirects(
            &HTTP_AGENT,
            "GET",
            jsonp_url,
            &[],
            None,
            None,
            SafeBody::None,
            fresh,
        )
    }) {
        Ok(r) => r
            .into_string()
            .map_err(|e| MiCloudError::network_error(format!("读取 JSONP 失败: {e}")))?,
        Err(ureq::Error::Status(code, _)) => {
            return Err(MiCloudError::storage_error(
                format!("获取 JSONP 下载地址失败 (HTTP {code})"),
                code as i32,
            ));
        }
        Err(ureq::Error::Transport(t)) => {
            return Err(MiCloudError::network_error(format!(
                "JSONP 网络失败: {}",
                sanitize_transport_error(&t)
            )));
        }
    };
    let payload = unwrap_jsonp_to_object(&raw_jsonp)?;
    let url = val_str(&payload, "url")
        .ok_or_else(|| MiCloudError::storage_error("JSONP 响应缺少 url", 50005))?
        .to_string();
    validate_http_url(&url, "JSONP 下载 URL")?;
    let meta = val_str(&payload, "meta")
        .ok_or_else(|| MiCloudError::storage_error("JSONP 响应缺少 meta", 50005))?
        .to_string();
    Ok((
        RustDownloadSpec {
            url,
            post_form_meta: Some(meta),
            expire_at_ms,
        },
        cookies,
    ))
}

pub fn drive_upload_file<P: AsRef<Path>>(
    cfg: &RustSessionConfig,
    parent_id: &str,
    file_name: &str,
    mime_type: &str,
    local_create_time_ms: i64,
    local_modify_time_ms: i64,
    source_path: P,
    expected_size_bytes: Option<u64>,
    expected_sha1: Option<&str>,
) -> Result<(RustUploadResult, RefreshedCookies), MiCloudError> {
    validate_cloud_id(parent_id, "parentId")?;
    validate_drive_name(file_name)?;
    let path = source_path.as_ref();
    if let SlimDetectResult::Found(_) = exif_parser::detect_slim_sha1_path_tristate(path) {
        return Err(MiCloudError::invalid_params(
            "检测到小米云端缩略图，已拦截上传以防顶包或重复备份",
            10008,
        ));
    }
    let meta = fs::metadata(path)
        .map_err(|e| MiCloudError::invalid_params(format!("无法读取待上传文件: {e}"), 10008))?;
    let size_bytes = meta.len();
    if size_bytes == 0 {
        return Err(MiCloudError::invalid_params("小米云盘不支持上传 0 字节空文件", 10008));
    }
    if size_bytes > MAX_SINGLE_FILE_BYTES {
        return Err(MiCloudError::file_too_large());
    }

    let summary = compute_kss_hashes_path(path, KSS_BLOCK_SIZE)
        .map_err(|e| MiCloudError::storage_error(format!("计算文件哈希失败: {e}"), 50005))?;
    if summary.total_size == 0 {
        return Err(MiCloudError::invalid_params("小米云盘不支持上传 0 字节空文件", 10008));
    }
    if summary.total_size > MAX_SINGLE_FILE_BYTES {
        return Err(MiCloudError::file_too_large());
    }
    verify_upload_pinning(&summary, expected_size_bytes, expected_sha1)?;

    let data_json = json!({
        "fileName": file_name,
        "size": summary.total_size,
        "sha1": summary.whole_sha1,
        "mimeType": if mime_type.trim().is_empty() { "application/octet-stream" } else { mime_type },
        "channel": "WEB",
        "parentId": parent_id,
        "localCreateTime": local_create_time_ms,
        "localModifyTime": local_modify_time_ms,
        "exifInfo": {},
    })
    .to_string();

    let block_infos: Vec<Value> = summary
        .blocks
        .iter()
        .map(|b| json!({ "sha1": b.sha1, "md5": b.md5, "size": b.size }))
        .collect();
    let kss_json = json!({
        "block_infos": block_infos,
        "splitSize": KSS_BLOCK_SIZE,
    })
    .to_string();

    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    let create_resp = execute_imi_post_form(
        &active_cfg,
        &["drive", "v2", "user", "files", "create"],
        &[
            ("data", &data_json),
            ("kss", &kss_json),
            ("temp", "false"),
            ("isClientUploadThumbnail", "false"),
        ],
        &mut cookies,
    )?;
    sync_active_token(&mut active_cfg, &cookies);

    let create_data = create_resp
        .get("data")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 data", 50005))?;

    if val_bool(create_data, "exists").unwrap_or(false) {
        let existing_id = validate_drive_rapid_dedup_response(
            create_data,
            &summary.whole_sha1,
            summary.total_size,
        )?;
        return Ok((
            RustUploadResult {
                file_id: existing_id,
                rapid_uploaded: true,
                sha1: summary.whole_sha1,
                size_bytes: summary.total_size as i64,
            },
            cookies,
        ));
    }

    let upload_id = val_id(create_data, "uploadId")
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 uploadId", 50005))?;
    let kss = create_data
        .get("kss")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 kss 信息", 50005))?;
    let file_meta = val_str(kss, "file_meta")
        .ok_or_else(|| MiCloudError::storage_error("KSS 响应缺少 file_meta", 50005))?
        .to_string();

    let commit_metas = upload_kss_blocks_from_file(path, &summary.blocks, kss)?;
    let commit_metas_json = serde_json::to_string(
        &commit_metas
            .into_iter()
            .map(|cm| json!({ "commit_meta": cm }))
            .collect::<Vec<_>>(),
    )
    .unwrap_or_else(|_| "[]".to_string());

    let commit_resp = execute_imi_post_form(
        &active_cfg,
        &["drive", "v2", "user", "files", "commit"],
        &[
            ("uploadId", &upload_id),
            ("file_meta", &file_meta),
            ("commit_metas", &commit_metas_json),
            ("parentId", parent_id),
            ("temp", "false"),
            ("isClientUploadThumbnail", "false"),
        ],
        &mut cookies,
    )?;

    let committed_id = commit_resp
        .get("data")
        .and_then(|d| val_id(d, "id"))
        .ok_or_else(|| MiCloudError::storage_error("提交上传响应缺少文件 ID", 50005))?;

    Ok((
        RustUploadResult {
            file_id: committed_id,
            rapid_uploaded: false,
            sha1: summary.whole_sha1,
            size_bytes: summary.total_size as i64,
        },
        cookies,
    ))
}

pub fn drive_upload_bytes(
    cfg: &RustSessionConfig,
    parent_id: &str,
    file_name: &str,
    mime_type: &str,
    bytes: &[u8],
) -> Result<(RustUploadResult, RefreshedCookies), MiCloudError> {
    validate_cloud_id(parent_id, "parentId")?;
    validate_drive_name(file_name)?;
    if bytes.is_empty() {
        return Err(MiCloudError::invalid_params("不支持上传空字节数组", 10008));
    }
    let summary = compute_kss_hashes_reader(Cursor::new(bytes), KSS_BLOCK_SIZE)
        .map_err(|e| MiCloudError::storage_error(format!("计算哈希失败: {e}"), 50005))?;
    let ts = now_ms() as i64;
    let data_json = json!({
        "fileName": file_name,
        "size": summary.total_size,
        "sha1": summary.whole_sha1,
        "mimeType": if mime_type.trim().is_empty() { "application/octet-stream" } else { mime_type },
        "channel": "WEB",
        "parentId": parent_id,
        "localCreateTime": ts,
        "localModifyTime": ts,
        "exifInfo": {},
    })
    .to_string();
    let block_infos: Vec<Value> = summary
        .blocks
        .iter()
        .map(|b| json!({ "sha1": b.sha1, "md5": b.md5, "size": b.size }))
        .collect();
    let kss_json = json!({ "block_infos": block_infos, "splitSize": KSS_BLOCK_SIZE }).to_string();

    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    let create_resp = execute_imi_post_form(
        &active_cfg,
        &["drive", "v2", "user", "files", "create"],
        &[
            ("data", &data_json),
            ("kss", &kss_json),
            ("temp", "false"),
            ("isClientUploadThumbnail", "false"),
        ],
        &mut cookies,
    )?;
    sync_active_token(&mut active_cfg, &cookies);

    let create_data = create_resp
        .get("data")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 data", 50005))?;
    if val_bool(create_data, "exists").unwrap_or(false) {
        let id = validate_drive_rapid_dedup_response(
            create_data,
            &summary.whole_sha1,
            summary.total_size,
        )?;
        return Ok((
            RustUploadResult {
                file_id: id,
                rapid_uploaded: true,
                sha1: summary.whole_sha1,
                size_bytes: summary.total_size as i64,
            },
            cookies,
        ));
    }
    let upload_id = val_id(create_data, "uploadId")
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 uploadId", 50005))?;
    let kss = create_data
        .get("kss")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 kss", 50005))?;
    let file_meta = val_str(kss, "file_meta")
        .ok_or_else(|| MiCloudError::storage_error("KSS 缺少 file_meta", 50005))?
        .to_string();
    let commit_metas = upload_kss_blocks_from_reader(Cursor::new(bytes), &summary.blocks, kss)?;
    let commit_metas_json = serde_json::to_string(
        &commit_metas
            .into_iter()
            .map(|cm| json!({ "commit_meta": cm }))
            .collect::<Vec<_>>(),
    )
    .unwrap_or_else(|_| "[]".to_string());
    let commit_resp = execute_imi_post_form(
        &active_cfg,
        &["drive", "v2", "user", "files", "commit"],
        &[
            ("uploadId", &upload_id),
            ("file_meta", &file_meta),
            ("commit_metas", &commit_metas_json),
            ("parentId", parent_id),
            ("temp", "false"),
            ("isClientUploadThumbnail", "false"),
        ],
        &mut cookies,
    )?;
    let id = commit_resp
        .get("data")
        .and_then(|d| val_id(d, "id"))
        .ok_or_else(|| MiCloudError::storage_error("提交上传响应缺少文件 ID", 50005))?;
    Ok((
        RustUploadResult {
            file_id: id,
            rapid_uploaded: false,
            sha1: summary.whole_sha1,
            size_bytes: summary.total_size as i64,
        },
        cookies,
    ))
}

/// Zero-copy Drive upload reading directly from an Android `ParcelFileDescriptor` fd via `pread64`.
pub fn drive_upload_raw_fd(
    cfg: &RustSessionConfig,
    parent_id: &str,
    file_name: &str,
    mime_type: &str,
    local_create_time_ms: i64,
    local_modify_time_ms: i64,
    raw_fd: i32,
    expected_size_bytes: Option<u64>,
    expected_sha1: Option<&str>,
) -> Result<(RustUploadResult, RefreshedCookies), MiCloudError> {
    validate_cloud_id(parent_id, "parentId")?;
    validate_drive_name(file_name)?;
    if let SlimDetectResult::Found(_) = exif_parser::detect_slim_sha1_raw_fd_tristate(raw_fd) {
        return Err(MiCloudError::invalid_params(
            "检测到小米云端缩略图，已拦截上传以防顶包或重复备份",
            10008,
        ));
    }
    let summary = compute_kss_hashes_raw_fd(raw_fd, KSS_BLOCK_SIZE)
        .map_err(|e| MiCloudError::storage_error(format!("计算文件哈希失败: {e}"), 50005))?;
    if summary.total_size == 0 {
        return Err(MiCloudError::invalid_params("小米云盘不支持上传 0 字节空文件", 10008));
    }
    if summary.total_size > MAX_SINGLE_FILE_BYTES {
        return Err(MiCloudError::file_too_large());
    }
    verify_upload_pinning(&summary, expected_size_bytes, expected_sha1)?;

    let data_json = json!({
        "fileName": file_name,
        "size": summary.total_size,
        "sha1": summary.whole_sha1,
        "mimeType": if mime_type.trim().is_empty() { "application/octet-stream" } else { mime_type },
        "channel": "WEB",
        "parentId": parent_id,
        "localCreateTime": local_create_time_ms,
        "localModifyTime": local_modify_time_ms,
        "exifInfo": {},
    })
    .to_string();

    let block_infos: Vec<Value> = summary
        .blocks
        .iter()
        .map(|b| json!({ "sha1": b.sha1, "md5": b.md5, "size": b.size }))
        .collect();
    let kss_json = json!({
        "block_infos": block_infos,
        "splitSize": KSS_BLOCK_SIZE,
    })
    .to_string();

    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    let create_resp = execute_imi_post_form(
        &active_cfg,
        &["drive", "v2", "user", "files", "create"],
        &[
            ("data", &data_json),
            ("kss", &kss_json),
            ("temp", "false"),
            ("isClientUploadThumbnail", "false"),
        ],
        &mut cookies,
    )?;
    sync_active_token(&mut active_cfg, &cookies);

    let create_data = create_resp
        .get("data")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 data", 50005))?;

    if val_bool(create_data, "exists").unwrap_or(false) {
        let existing_id = validate_drive_rapid_dedup_response(
            create_data,
            &summary.whole_sha1,
            summary.total_size,
        )?;
        return Ok((
            RustUploadResult {
                file_id: existing_id,
                rapid_uploaded: true,
                sha1: summary.whole_sha1,
                size_bytes: summary.total_size as i64,
            },
            cookies,
        ));
    }

    let upload_id = val_id(create_data, "uploadId")
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 uploadId", 50005))?;
    let kss = create_data
        .get("kss")
        .filter(|v| v.is_object())
        .ok_or_else(|| MiCloudError::storage_error("创建上传响应缺少 kss 信息", 50005))?;
    let file_meta = val_str(kss, "file_meta")
        .ok_or_else(|| MiCloudError::storage_error("KSS 响应缺少 file_meta", 50005))?
        .to_string();

    let reader = PreadReader::from_raw_fd(raw_fd)
        .map_err(|e| MiCloudError::storage_error(format!("复用上传 fd 失败: {e}"), 50005))?;
    let commit_metas = upload_kss_blocks_from_pread(&reader, &summary.blocks, kss)?;
    let commit_metas_json = serde_json::to_string(
        &commit_metas
            .into_iter()
            .map(|cm| json!({ "commit_meta": cm }))
            .collect::<Vec<_>>(),
    )
    .unwrap_or_else(|_| "[]".to_string());

    let commit_resp = execute_imi_post_form(
        &active_cfg,
        &["drive", "v2", "user", "files", "commit"],
        &[
            ("uploadId", &upload_id),
            ("file_meta", &file_meta),
            ("commit_metas", &commit_metas_json),
            ("parentId", parent_id),
            ("temp", "false"),
            ("isClientUploadThumbnail", "false"),
        ],
        &mut cookies,
    )?;

    let committed_id = commit_resp
        .get("data")
        .and_then(|d| val_id(d, "id"))
        .ok_or_else(|| MiCloudError::storage_error("提交上传响应缺少文件 ID", 50005))?;

    Ok((
        RustUploadResult {
            file_id: committed_id,
            rapid_uploaded: false,
            sha1: summary.whole_sha1,
            size_bytes: summary.total_size as i64,
        },
        cookies,
    ))
}

pub fn drive_rename(
    cfg: &RustSessionConfig,
    record_id: &str,
    new_name: &str,
) -> Result<RefreshedCookies, MiCloudError> {
    validate_cloud_id(record_id, "recordId")?;
    validate_drive_name(new_name)?;
    let mut cookies = RefreshedCookies::default();
    execute_imi_post_form(
        cfg,
        &["drive", "v2", "user", "records", "rename"],
        &[("id", record_id), ("newName", new_name), ("channel", "WEB")],
        &mut cookies,
    )?;
    Ok(cookies)
}

fn is_drive_task_in_progress(status: &str) -> bool {
    matches!(
        status.trim().to_ascii_uppercase().as_str(),
        "RUNNING" | "PENDING" | "INIT" | "WAITING" | "PROCESSING"
    )
}

fn is_drive_task_success_status(status: &str) -> bool {
    matches!(
        status.trim().to_ascii_uppercase().as_str(),
        "SUCCESS" | "PARTIAL_SUCCESS" | "PARTIAL_FAILED" | "COMPLETED"
    )
}

fn resolve_drive_delete_chunk(
    chunk: &[RustDeleteTarget],
    final_data: &Value,
) -> (Vec<String>, Vec<RustBatchFailure>) {
    let status = val_str(final_data, "status").unwrap_or("FAILED");
    let raw_failures = parse_drive_failed_records(final_data);
    let raw_failures_empty = raw_failures.is_empty();

    // Treat 11002 (NOT_FOUND / already deleted) as idempotent success for Drive DELETE.
    let mut real_failures = Vec::new();
    for f in raw_failures {
        if f.err_code == 11002 && !f.record_id.is_empty() {
            continue;
        }
        real_failures.push(f);
    }

    let has_unattributed_failure = real_failures.iter().any(|f| f.record_id.is_empty());
    let status_upper = status.trim().to_ascii_uppercase();
    let status_allowed = is_drive_task_success_status(&status_upper);
    let partial_failed_without_details = status_upper == "PARTIAL_FAILED" && raw_failures_empty;
    let status_is_explicit_failed = status_upper == "FAILED";

    let default_err_code = real_failures
        .first()
        .map(|f| f.err_code)
        .or_else(|| val_i32(final_data, "errCode"))
        .unwrap_or(-1);
    let default_err_msg = real_failures
        .first()
        .and_then(|f| f.message.clone())
        .or_else(|| {
            val_str(final_data, "errMessage")
                .or_else(|| val_str(final_data, "message"))
                .map(str::to_string)
        })
        .or_else(|| Some(format!("云盘任务未返回明确成功状态 (status={status})")));

    // On FAILED status, NEVER mark any unlisted chunk item as succeeded: preserve explicit
    // per-record failure details and mark any remaining unlisted items as failed too.
    if status_is_explicit_failed && !has_unattributed_failure && !real_failures.is_empty() {
        let mut by_id: std::collections::HashMap<&str, &RustBatchFailure> =
            std::collections::HashMap::new();
        for f in &real_failures {
            by_id.insert(f.record_id.as_str(), f);
        }
        let failures = chunk
            .iter()
            .map(|t| {
                if let Some(existing) = by_id.get(t.id.as_str()) {
                    (*existing).clone()
                } else {
                    RustBatchFailure {
                        record_id: t.id.clone(),
                        err_code: default_err_code,
                        message: default_err_msg.clone(),
                    }
                }
            })
            .collect();
        return (Vec::new(), failures);
    }

    let fail_whole_chunk = has_unattributed_failure
        || !status_allowed
        || partial_failed_without_details;

    if fail_whole_chunk {
        let failures = chunk
            .iter()
            .map(|t| RustBatchFailure {
                record_id: t.id.clone(),
                err_code: default_err_code,
                message: default_err_msg.clone(),
            })
            .collect();
        return (Vec::new(), failures);
    }

    let failed_set: std::collections::HashSet<&str> = real_failures
        .iter()
        .map(|f| f.record_id.as_str())
        .filter(|s| !s.is_empty())
        .collect();
    let mut succeeded = Vec::new();
    for t in chunk {
        if !failed_set.contains(t.id.as_str()) {
            succeeded.push(t.id.clone());
        }
    }
    (succeeded, real_failures)
}

pub fn drive_move_to_trash(
    cfg: &RustSessionConfig,
    targets: &[RustDeleteTarget],
) -> Result<(RustBatchOpResult, RefreshedCookies), MiCloudError> {
    let mut active_cfg = cfg.clone();
    let mut cookies = RefreshedCookies::default();
    let mut all_succeeded = Vec::new();
    let mut all_failures = Vec::new();

    for chunk in targets.chunks(MAX_BATCH_DELETE_SIZE) {
        let records_json = serde_json::to_string(
            &chunk
                .iter()
                .map(|t| json!({ "id": t.id, "type": t.wire_type }))
                .collect::<Vec<_>>(),
        )
        .unwrap_or_else(|_| "[]".to_string());

        let resp = execute_imi_post_form(
            &active_cfg,
            &["drive", "v2", "user", "records", "filemanager"],
            &[("operateType", "DELETE"), ("operateRecords", &records_json)],
            &mut cookies,
        )?;
        sync_active_token(&mut active_cfg, &cookies);

        let task_data = resp
            .get("data")
            .filter(|v| v.is_object())
            .ok_or_else(|| MiCloudError::api_error(-1, "删除任务响应缺少 data"))?;
        let task_id = val_id(task_data, "taskId")
            .ok_or_else(|| MiCloudError::api_error(-1, "删除任务响应缺少 taskId"))?;
        let interval_ms = val_i64(task_data, "interval").unwrap_or(200).clamp(1, 5000) as u64;

        let final_data = poll_drive_task(&mut active_cfg, &task_id, interval_ms, &mut cookies)?;
        let (succeeded, failures) = resolve_drive_delete_chunk(chunk, &final_data);
        all_succeeded.extend(succeeded);
        all_failures.extend(failures);
    }

    Ok((
        RustBatchOpResult {
            succeeded_ids: all_succeeded,
            failures: all_failures,
        },
        cookies,
    ))
}

fn poll_drive_task(
    active_cfg: &mut RustSessionConfig,
    task_id: &str,
    interval_ms: u64,
    cookies: &mut RefreshedCookies,
) -> Result<Value, MiCloudError> {
    for _ in 0..MAX_TASK_POLL_ATTEMPTS {
        let resp = execute_imi_get_json(
            active_cfg,
            &["drive", "v2", "user", "records", "taskquery"],
            &[("taskId", task_id.to_string())],
            cookies,
        )?;
        sync_active_token(active_cfg, cookies);
        let data = resp
            .get("data")
            .filter(|v| v.is_object())
            .cloned()
            .ok_or_else(|| MiCloudError::api_error(-1, "任务查询响应缺少 data"))?;
        let status = val_str(&data, "status").unwrap_or("FAILED");
        if !is_drive_task_in_progress(status) {
            return Ok(data);
        }
        std::thread::sleep(Duration::from_millis(interval_ms));
    }
    Err(MiCloudError::api_error(-1, "小米云盘删除任务轮询超时"))
}

fn parse_drive_failed_records(task_data: &Value) -> Vec<RustBatchFailure> {
    task_data
        .get("failedRecords")
        .or_else(|| task_data.get("failRecords"))
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .map(|obj| {
                    let record_id = val_id(obj, "id")
                        .or_else(|| val_id(obj, "recordId"))
                        .or_else(|| obj.get("from").and_then(|f| val_id(f, "id")))
                        .or_else(|| obj.get("record").and_then(|r| val_id(r, "id")))
                        .unwrap_or_default();
                    RustBatchFailure {
                        record_id,
                        err_code: val_i32(obj, "errCode")
                            .or_else(|| val_i32(obj, "code"))
                            .unwrap_or(-1),
                        message: val_str(obj, "errMessage")
                            .or_else(|| val_str(obj, "message"))
                            .map(str::to_string),
                    }
                })
                .collect()
        })
        .unwrap_or_default()
}

pub fn drive_list_trash(
    cfg: &RustSessionConfig,
    cursor: Option<&str>,
) -> Result<(RustTrashPage, RefreshedCookies), MiCloudError> {
    let mut cookies = RefreshedCookies::default();
    let root = execute_imi_get_json(
        cfg,
        &["drive", "user", "trash"],
        &[("cursor", cursor.unwrap_or("").to_string())],
        &mut cookies,
    )?;
    let Some(data) = root.get("data").filter(|v| v.is_object()) else {
        return Ok((
            RustTrashPage {
                items: vec![],
                has_more: false,
                next_cursor: None,
            },
            cookies,
        ));
    };
    let items: Vec<RustTrashItem> = data
        .get("list")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .map(|obj| RustTrashItem {
                    id: val_id(obj, "id").unwrap_or_default(),
                    name: val_str(obj, "name").unwrap_or_default().to_string(),
                    size_bytes: val_i64(obj, "size").unwrap_or(0),
                    wire_type: val_str(obj, "type").unwrap_or("other").to_ascii_lowercase(),
                    extension: val_str(obj, "label").map(str::to_string),
                    modify_time_ms: val_i64(obj, "modifyTime").unwrap_or(0),
                })
                .collect()
        })
        .unwrap_or_default();
    Ok((
        RustTrashPage {
            items,
            has_more: val_bool(data, "hasMore").unwrap_or(false),
            next_cursor: val_str(data, "cursor").map(str::to_string),
        },
        cookies,
    ))
}

pub fn drive_restore_trash(
    cfg: &RustSessionConfig,
    trash_id: &str,
) -> Result<RefreshedCookies, MiCloudError> {
    validate_cloud_id(trash_id, "trashId")?;
    let mut cookies = RefreshedCookies::default();
    execute_imi_post_form(
        cfg,
        &["drive", "user", "trash", trash_id, "restore"],
        &[],
        &mut cookies,
    )?;
    Ok(cookies)
}

pub fn drive_purge_trash(
    cfg: &RustSessionConfig,
    trash_id: &str,
) -> Result<RefreshedCookies, MiCloudError> {
    validate_cloud_id(trash_id, "trashId")?;
    let mut cookies = RefreshedCookies::default();
    execute_imi_post_form(
        cfg,
        &["drive", "user", "trash", trash_id, "purge"],
        &[],
        &mut cookies,
    )?;
    Ok(cookies)
}

// =============================================================================
// Shared KSS 4 MiB Streaming Block Uploader (zero i.mi.com cookies sent to KSS)
// =============================================================================

fn upload_kss_blocks_from_file<P: AsRef<Path>>(
    path: P,
    blocks: &[crate::hasher::BlockDigest],
    kss_obj: &Value,
) -> Result<Vec<String>, MiCloudError> {
    let file = File::open(path)
        .map_err(|e| MiCloudError::storage_error(format!("重开上传文件失败: {e}"), 50005))?;
    let pread = PreadReader::from_file(file);
    upload_kss_blocks_from_pread(&pread, blocks, kss_obj)
}

fn upload_kss_blocks_from_pread(
    reader: &PreadReader,
    blocks: &[crate::hasher::BlockDigest],
    kss_obj: &Value,
) -> Result<Vec<String>, MiCloudError> {
    let (file_meta, node_urls, block_metas) = parse_kss_upload_header(kss_obj, blocks.len())?;
    let max_block_size = blocks.iter().map(|b| b.size).max().unwrap_or(0).min(KSS_BLOCK_SIZE);
    let mut commit_metas = Vec::with_capacity(blocks.len());
    let mut block_buf = vec![0u8; max_block_size];
    let mut file_offset: u64 = 0;

    for (idx, block) in blocks.iter().enumerate() {
        let meta_obj = &block_metas[idx];
        let is_existed = val_bool(meta_obj, "is_existed").unwrap_or(false);

        if is_existed {
            // Skip reading already-uploaded KSS blocks completely via offset jump!
            let cm = val_str(meta_obj, "commit_meta").ok_or_else(|| {
                MiCloudError::storage_error(format!("已存在分块({idx})缺少 commit_meta"), 50005)
            })?;
            commit_metas.push(cm.to_string());
        } else {
            let slice = &mut block_buf[..block.size];
            reader.read_exact_at_offset(file_offset, slice).map_err(|e| {
                MiCloudError::storage_error(format!("读取上传分块({idx})失败: {e}"), 50005)
            })?;
            let block_meta = val_str(meta_obj, "block_meta").ok_or_else(|| {
                MiCloudError::storage_error(format!("分块({idx})缺少 block_meta"), 50005)
            })?;
            let cm = upload_kss_block_with_failover(&node_urls, file_meta, block_meta, slice, idx)?;
            commit_metas.push(cm);
        }
        file_offset += block.size as u64;
    }

    Ok(commit_metas)
}

fn upload_kss_blocks_from_reader<R: Read>(
    mut reader: R,
    blocks: &[crate::hasher::BlockDigest],
    kss_obj: &Value,
) -> Result<Vec<String>, MiCloudError> {
    let (file_meta, node_urls, block_metas) = parse_kss_upload_header(kss_obj, blocks.len())?;
    let max_block_size = blocks.iter().map(|b| b.size).max().unwrap_or(0).min(KSS_BLOCK_SIZE);
    let mut commit_metas = Vec::with_capacity(blocks.len());
    let mut block_buf = vec![0u8; max_block_size];

    for (idx, block) in blocks.iter().enumerate() {
        let meta_obj = &block_metas[idx];
        let is_existed = val_bool(meta_obj, "is_existed").unwrap_or(false);
        let slice = &mut block_buf[..block.size];
        reader
            .read_exact(slice)
            .map_err(|e| MiCloudError::storage_error(format!("读取上传分块({idx})失败: {e}"), 50005))?;

        if is_existed {
            let cm = val_str(meta_obj, "commit_meta")
                .ok_or_else(|| MiCloudError::storage_error(format!("已存在分块({idx})缺少 commit_meta"), 50005))?;
            commit_metas.push(cm.to_string());
        } else {
            let block_meta = val_str(meta_obj, "block_meta")
                .ok_or_else(|| MiCloudError::storage_error(format!("分块({idx})缺少 block_meta"), 50005))?;
            let cm = upload_kss_block_with_failover(&node_urls, file_meta, block_meta, slice, idx)?;
            commit_metas.push(cm);
        }
    }

    Ok(commit_metas)
}

fn upload_kss_block_with_failover(
    node_urls: &[String],
    file_meta: &str,
    block_meta: &str,
    block_data: &[u8],
    block_index: usize,
) -> Result<String, MiCloudError> {
    if node_urls.is_empty() {
        return Err(MiCloudError::storage_error("KSS 响应缺少可用的 node_urls", 50005));
    }
    let mut last_err: Option<MiCloudError> = None;
    for node_url in node_urls {
        match upload_single_kss_block(node_url, file_meta, block_meta, block_data, block_index) {
            Ok(cm) => return Ok(cm),
            Err(e) => {
                let retryable_node_err = e.kind == "NETWORK_ERROR" || (e.code >= 500 && e.code < 600);
                last_err = Some(e);
                if !retryable_node_err {
                    break;
                }
            }
        }
    }
    Err(last_err.unwrap_or_else(|| MiCloudError::storage_error("KSS 响应缺少可用的 node_urls", 50005)))
}

fn parse_kss_upload_header<'a>(
    kss_obj: &'a Value,
    expected_blocks: usize,
) -> Result<(&'a str, Vec<String>, &'a Vec<Value>), MiCloudError> {
    if let Some(stat) = val_str(kss_obj, "stat") {
        if !stat.eq_ignore_ascii_case("OK") {
            return Err(MiCloudError::storage_error(
                format!("KSS 上传初始化失败: stat={stat}"),
                50005,
            ));
        }
    }
    let file_meta = val_str(kss_obj, "file_meta")
        .ok_or_else(|| MiCloudError::storage_error("KSS 响应缺少 file_meta", 50005))?;
    let node_urls: Vec<String> = kss_obj
        .get("node_urls")
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter_map(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
                .collect()
        })
        .unwrap_or_default();
    let block_metas = kss_obj
        .get("block_metas")
        .and_then(Value::as_array)
        .ok_or_else(|| MiCloudError::storage_error("KSS 响应缺少 block_metas", 50005))?;

    if block_metas.len() != expected_blocks {
        return Err(MiCloudError::storage_error(
            format!(
                "KSS block_metas 数量({})与本地分块数({})不匹配",
                block_metas.len(),
                expected_blocks
            ),
            50005,
        ));
    }
    Ok((file_meta, node_urls, block_metas))
}

fn upload_single_kss_block(
    node_url: &str,
    file_meta: &str,
    block_meta: &str,
    block_data: &[u8],
    block_index: usize,
) -> Result<String, MiCloudError> {
    validate_http_url(node_url, "KSS 上传节点 URL")?;
    let mut chunk_pos = 0usize;
    let mut kss_upload_id: Option<String> = None;

    for _ in 0..MAX_CONTINUE_UPLOAD_ITERATIONS {
        if chunk_pos >= block_data.len() {
            return Err(MiCloudError::storage_error(
                format!("KSS 分块({block_index})偏移越界: chunk_pos={chunk_pos}"),
                50005,
            ));
        }
        let url = build_kss_chunk_url(
            node_url,
            chunk_pos,
            file_meta,
            block_meta,
            kss_upload_id.as_deref(),
        );
        // Intentionally NO i.mi.com cookies sent to KSS nodes.
        let payload = &block_data[chunk_pos..];
        let resp = match call_with_presend_transport_retry(MAX_TRANSPORT_RETRIES, |fresh| {
            execute_with_safe_redirects(
                &HTTP_AGENT,
                "POST",
                &url,
                &[],
                None,
                None,
                SafeBody::Bytes {
                    content_type: "application/octet-stream",
                    data: payload,
                },
                fresh,
            )
        }) {
            Ok(r) => r,
            Err(ureq::Error::Status(code, _)) => {
                return Err(MiCloudError::storage_error(
                    format!("KSS 上传节点返回异常 HTTP {code} (block={block_index})"),
                    code as i32,
                ));
            }
            Err(ureq::Error::Transport(t)) => {
                return Err(MiCloudError::network_error(format!(
                    "KSS 分块上传网络失败: {}",
                    sanitize_transport_error(&t)
                )));
            }
        };
        let raw = resp
            .into_string()
            .map_err(|e| MiCloudError::network_error(format!("读取 KSS 响应失败: {e}")))?;
        let kss_json = parse_mi_json(&raw)?;
        match val_str(&kss_json, "stat") {
            Some("BLOCK_COMPLETED") => {
                let cm = val_str(&kss_json, "commit_meta")
                    .ok_or_else(|| MiCloudError::storage_error("KSS BLOCK_COMPLETED 缺少 commit_meta", 50005))?;
                return Ok(cm.to_string());
            }
            Some("CONTINUE_UPLOAD") => {
                let raw_next_pos = val_i64(&kss_json, "next_pos")
                    .ok_or_else(|| MiCloudError::storage_error("KSS CONTINUE_UPLOAD 缺少 next_pos", 50005))?;
                let next_pos = usize::try_from(raw_next_pos).map_err(|_| {
                    MiCloudError::storage_error(
                        format!("KSS CONTINUE_UPLOAD 返回非法 next_pos={raw_next_pos}"),
                        50005,
                    )
                })?;
                if next_pos <= chunk_pos || next_pos > block_data.len() {
                    return Err(MiCloudError::storage_error(
                        format!("KSS CONTINUE_UPLOAD 返回无效 next_pos={next_pos}"),
                        50005,
                    ));
                }
                if let Some(uid) = val_str(&kss_json, "upload_id") {
                    kss_upload_id = Some(uid.to_string());
                }
                if kss_upload_id.is_none() {
                    return Err(MiCloudError::storage_error("KSS CONTINUE_UPLOAD 缺少 upload_id", 50005));
                }
                chunk_pos = next_pos;
            }
            other => {
                return Err(MiCloudError::storage_error(
                    format!("KSS 分块({block_index})上传失败: stat={}", other.unwrap_or("UNKNOWN")),
                    50005,
                ));
            }
        }
    }
    Err(MiCloudError::storage_error(
        format!("KSS 分块({block_index})分片上传次数超出上限"),
        50005,
    ))
}

pub fn build_kss_chunk_url(
    node_url: &str,
    chunk_pos: usize,
    file_meta: &str,
    block_meta: &str,
    upload_id: Option<&str>,
) -> String {
    let mut url = format!(
        "{}/upload_block_chunk?chunk_pos={}&&file_meta={}&block_meta={}",
        node_url.trim_end_matches('/'),
        chunk_pos,
        urlencoding::encode(file_meta),
        urlencoding::encode(block_meta),
    );
    if let Some(uid) = upload_id {
        if !uid.is_empty() {
            url.push_str("&upload_id=");
            url.push_str(&urlencoding::encode(uid));
        }
    }
    url
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    #[test]
    fn kss_chunk_url_preserves_double_ampersand() {
        let url = build_kss_chunk_url("https://kss.example.com/", 0, "fm+1", "bm/2", Some("u9"));
        assert!(url.starts_with("https://kss.example.com/upload_block_chunk?chunk_pos=0&&file_meta="));
        assert!(url.contains("&upload_id=u9"));
    }

    #[test]
    fn data_uri_thumbnail_decodes_in_rust_and_handles_multibyte_utf8_without_panic() {
        let cfg = RustSessionConfig {
            user_id: "1".into(),
            service_token: "st".into(),
            i_mi_base_url: "https://i.mi.com".into(),
            list_gap_ms: 0,
        };
        let (bytes, _) = download_thumbnail_url(&cfg, "data:image/jpeg;base64,aGVsbG8=").unwrap();
        assert_eq!(bytes, b"hello");

        // Must NOT panic on non-ASCII string whose multi-byte char crosses byte index 5
        let err = download_thumbnail_url(&cfg, "图片123");
        assert!(err.is_err());
    }

    #[test]
    fn parse_drive_failed_records_extracts_nested_from_and_record_ids() {
        let task_data = serde_json::json!({
            "failedRecords": [
                { "from": { "id": "rec_from_1" }, "errCode": 11002, "errMessage": "missing" },
                { "record": { "id": "rec_nested_2" }, "code": 50005, "message": "busy" }
            ]
        });
        let failures = parse_drive_failed_records(&task_data);
        assert_eq!(failures.len(), 2);
        assert_eq!(failures[0].record_id, "rec_from_1");
        assert_eq!(failures[1].record_id, "rec_nested_2");
    }

    #[test]
    fn parse_content_range_total_extracts_file_size() {
        assert_eq!(parse_content_range_raw_total("bytes 0-0/3572144"), Some(3_572_144));
        assert_eq!(parse_content_range_raw_total("bytes 0-0/0"), Some(0));
        assert_eq!(parse_content_range_raw_total("bytes 0-0/*"), None);
    }

    #[test]
    fn gallery_create_upload_rejects_missing_kss_when_file_exists_false_or_absent() {
        let local_sha1 = "0123456789abcdef0123456789abcdef01234567";
        let local_size = 4096u64;

        // Explicit fileExists=false with missing kss -> MUST error (never silent rapid upload!)
        let resp_false = serde_json::json!({
            "code": 0,
            "data": { "content": { "id": "999" }, "fileExists": false }
        });
        assert!(parse_gallery_create_upload_response(&resp_false, local_sha1, local_size).is_err());

        // Missing fileExists AND missing kss -> MUST error
        let resp_missing = serde_json::json!({
            "code": 0,
            "data": { "content": { "id": "999" } }
        });
        assert!(parse_gallery_create_upload_response(&resp_missing, local_sha1, local_size).is_err());

        // Explicit fileExists=true with active status -> valid rapid upload
        let resp_rapid = serde_json::json!({
            "code": 0,
            "data": { "content": { "id": "999", "status": "custom" }, "fileExists": true }
        });
        let (fid, rapid, kss) =
            parse_gallery_create_upload_response(&resp_rapid, local_sha1, local_size).unwrap();
        assert_eq!(fid, "999");
        assert!(rapid);
        assert!(kss.is_none());

        // Explicit fileExists=true with matching sha1 (case-insensitive) and size -> valid rapid upload
        let resp_rapid_match = serde_json::json!({
            "code": 0,
            "data": {
                "content": {
                    "id": "999",
                    "status": "custom",
                    "sha1": local_sha1.to_ascii_uppercase(),
                    "size": local_size
                },
                "fileExists": true
            }
        });
        assert!(parse_gallery_create_upload_response(&resp_rapid_match, local_sha1, local_size).is_ok());

        // Explicit fileExists=true with mismatched sha1 -> MUST error
        let resp_bad_sha1 = serde_json::json!({
            "code": 0,
            "data": {
                "content": {
                    "id": "999",
                    "status": "custom",
                    "sha1": "ffffffffffffffffffffffffffffffffffffffff",
                    "size": local_size
                },
                "fileExists": true
            }
        });
        let err_sha1 =
            parse_gallery_create_upload_response(&resp_bad_sha1, local_sha1, local_size).unwrap_err();
        assert_eq!(err_sha1.kind, "STORAGE_ERROR");
        assert_eq!(err_sha1.code, 50005);
        assert!(err_sha1.message.contains("指纹与本地原件不一致"));

        // Explicit fileExists=true with mismatched positive size -> MUST error
        let resp_bad_size = serde_json::json!({
            "code": 0,
            "data": {
                "content": {
                    "id": "999",
                    "status": "custom",
                    "sha1": local_sha1,
                    "size": 1234
                },
                "fileExists": true
            }
        });
        let err_size =
            parse_gallery_create_upload_response(&resp_bad_size, local_sha1, local_size).unwrap_err();
        assert_eq!(err_size.kind, "STORAGE_ERROR");
        assert_eq!(err_size.code, 50005);

        // Explicit fileExists=true with deleted status -> MUST error
        let resp_deleted = serde_json::json!({
            "code": 0,
            "data": { "content": { "id": "999", "status": "deleted" }, "fileExists": true }
        });
        assert!(parse_gallery_create_upload_response(&resp_deleted, local_sha1, local_size).is_err());

        // Step 3 commit response rejects non-OK kss.stat and adopts canonical id
        let commit_bad = serde_json::json!({ "data": { "kss": { "stat": "FAILED" } } });
        assert!(validate_gallery_commit_response(&commit_bad, "1".into()).is_err());
        let commit_ok = serde_json::json!({ "data": { "kss": { "stat": "OK" }, "content": { "id": "canonical_2" } } });
        assert_eq!(validate_gallery_commit_response(&commit_ok, "1".into()).unwrap(), "canonical_2");
    }

    #[test]
    fn drive_delete_chunk_enforces_status_allowlist_and_11002_idempotency() {
        let targets = vec![
            RustDeleteTarget { id: "a".into(), wire_type: "pic".into() },
            RustDeleteTarget { id: "b".into(), wire_type: "pic".into() },
        ];
        // Unknown status fails whole chunk
        let unknown = serde_json::json!({ "status": "UNKNOWN_STATE" });
        let (ok, fail) = resolve_drive_delete_chunk(&targets, &unknown);
        assert!(ok.is_empty());
        assert_eq!(fail.len(), 2);

        // 11002 failure is idempotent success
        let partial_11002 = serde_json::json!({
            "status": "PARTIAL_SUCCESS",
            "failedRecords": [{ "id": "a", "errCode": 11002, "errMessage": "not found" }]
        });
        let (ok2, fail2) = resolve_drive_delete_chunk(&targets, &partial_11002);
        assert_eq!(ok2, vec!["a".to_string(), "b".to_string()]);
        assert!(fail2.is_empty());

        // Blank recordId failure fails whole chunk
        let blank_fail = serde_json::json!({
            "status": "PARTIAL_FAILED",
            "failedRecords": [{ "errCode": 50005, "errMessage": "internal" }]
        });
        let (ok3, fail3) = resolve_drive_delete_chunk(&targets, &blank_fail);
        assert!(ok3.is_empty());
        assert_eq!(fail3.len(), 2);

        // FAILED with only partial failedRecords MUST NOT mark unlisted items succeeded!
        let partial_on_failed = serde_json::json!({
            "status": "FAILED",
            "failedRecords": [{ "id": "a", "errCode": 50001, "errMessage": "aborted" }]
        });
        let (ok4, fail4) = resolve_drive_delete_chunk(&targets, &partial_on_failed);
        assert!(ok4.is_empty());
        assert_eq!(fail4.len(), 2);

        // PARTIAL_FAILED with empty failedRecords MUST fail whole chunk!
        let empty_partial_fail = serde_json::json!({
            "status": "PARTIAL_FAILED",
            "failedRecords": []
        });
        let (ok5, fail5) = resolve_drive_delete_chunk(&targets, &empty_partial_fail);
        assert!(ok5.is_empty());
        assert_eq!(fail5.len(), 2);

        // HTTPS-only URL validation blocks non-loopback cleartext HTTP while allowing loopback tests
        assert!(validate_http_url("https://c3.xmssmc.mws.xiaomi.net/obj", "u").is_ok());
        assert!(validate_http_url("http://127.0.0.1:8080/obj", "u").is_ok());
        assert!(validate_http_url("http://c3.xmssmc.mws.xiaomi.net/obj", "u").is_err());

        assert!(is_drive_task_in_progress("PENDING"));
        assert!(is_drive_task_in_progress("INIT"));
        assert!(is_drive_task_in_progress("WAITING"));
    }

    #[test]
    fn probe_retries_dropped_socket_and_rejects_zero_byte_and_supports_post_meta() {
        // Test 1: First TCP connection drops immediately (simulates os error 103/104), second returns 200 Content-Length
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = std::thread::spawn(move || {
            // Attempt 1: accept and drop immediately
            if let Ok((stream, _)) = listener.accept() {
                drop(stream);
            }
            // Attempt 2: respond to HEAD with valid Content-Length
            if let Ok((mut stream, _)) = listener.accept() {
                let mut req_buf = [0u8; 1024];
                let _ = stream.read(&mut req_buf);
                let _ = stream.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Length: 4321098\r\nConnection: close\r\n\r\n",
                );
            }
            // Attempt 3: POST meta probe with Range: bytes=0-0 -> 206 Content-Range
            if let Ok((mut stream, _)) = listener.accept() {
                let mut req_buf = [0u8; 1024];
                let _ = stream.read(&mut req_buf);
                let _ = stream.write_all(
                    b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/987654\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx",
                );
            }
            // Attempt 4: HEAD with Content-Length: 0 -> MUST be rejected!
            if let Ok((mut stream, _)) = listener.accept() {
                let mut req_buf = [0u8; 1024];
                let _ = stream.read(&mut req_buf);
                let _ = stream.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                );
            }
        });

        let get_spec = RustDownloadSpec {
            url: format!("http://{addr}/obj?i=1&s=SECRET"),
            post_form_meta: None,
            expire_at_ms: None,
        };
        assert_eq!(probe_download_spec_size(&VERIFY_HTTP_AGENT, &get_spec).unwrap(), 4_321_098);

        let post_spec = RustDownloadSpec {
            url: format!("http://{addr}/post_obj"),
            post_form_meta: Some("meta_payload".into()),
            expire_at_ms: None,
        };
        assert_eq!(probe_download_spec_size(&VERIFY_HTTP_AGENT, &post_spec).unwrap(), 987_654);

        let zero_spec = RustDownloadSpec {
            url: format!("http://{addr}/zero_obj"),
            post_form_meta: None,
            expire_at_ms: None,
        };
        assert!(probe_download_spec_size(&VERIFY_HTTP_AGENT, &zero_spec).is_err());

        handle.join().unwrap();
    }

    #[test]
    fn presend_retry_only_allows_dns_connect_proxy_and_post_never_retries_after_send() {
        use std::sync::atomic::AtomicUsize;
        use std::sync::Arc;

        // 1. Predicate strictly allows pre-send error kinds only
        assert!(is_retryable_presend_kind(ureq::ErrorKind::Dns));
        assert!(is_retryable_presend_kind(ureq::ErrorKind::ConnectionFailed));
        assert!(is_retryable_presend_kind(ureq::ErrorKind::ProxyConnect));
        assert!(!is_retryable_presend_kind(ureq::ErrorKind::Io));
        assert!(!is_retryable_presend_kind(ureq::ErrorKind::BadStatus));
        assert!(!is_retryable_presend_kind(ureq::ErrorKind::BadHeader));
        assert!(!is_retryable_presend_kind(ureq::ErrorKind::TooManyRedirects));
        assert!(!is_retryable_presend_kind(ureq::ErrorKind::InvalidUrl));

        // 2. execute_imi_post_form MUST NOT retry when socket drops after receiving POST request (Io)
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(false).unwrap();
        let addr = listener.local_addr().unwrap();
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_bg = Arc::clone(&hits);
        let handle = std::thread::spawn(move || {
            // Only accept once; if a buggy retry connects again, accept_timeout won't mask it
            if let Ok((mut stream, _)) = listener.accept() {
                hits_bg.fetch_add(1, Ordering::SeqCst);
                let mut buf = [0u8; 1024];
                let _ = stream.read(&mut buf);
                drop(stream); // simulates post-send Io / UnexpectedEof
            }
        });

        let cfg = RustSessionConfig {
            user_id: "1".into(),
            service_token: "tok".into(),
            i_mi_base_url: format!("http://{addr}"),
            list_gap_ms: 0,
        };
        let mut cookies = RefreshedCookies::default();
        let err = execute_imi_post_form(&cfg, &["gallery", "user", "full"], &[("k", "v")], &mut cookies);
        assert!(err.is_err());
        handle.join().unwrap();
        assert_eq!(hits.load(Ordering::SeqCst), 1);

        // 3. call_with_presend_transport_retry DOES retry on pre-send ConnectionFailed
        let dead_port = {
            let tmp = TcpListener::bind("127.0.0.1:0").unwrap();
            tmp.local_addr().unwrap().port()
        };
        let ok_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let ok_addr = ok_listener.local_addr().unwrap();
        let ok_handle = std::thread::spawn(move || {
            if let Ok((mut stream, _)) = ok_listener.accept() {
                let mut buf = [0u8; 1024];
                let _ = stream.read(&mut buf);
                let _ = stream.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\n{\"code\":0}",
                );
            }
        });
        let mut attempts = 0usize;
        let mut saw_fresh_retry = false;
        let resp = call_with_presend_transport_retry(3, |fresh| {
            attempts += 1;
            if attempts == 1 {
                FRESH_HTTP_AGENT
                    .post(&format!("http://127.0.0.1:{dead_port}/dead"))
                    .send_form(&[("a", "b")])
            } else {
                saw_fresh_retry = fresh;
                FRESH_HTTP_AGENT
                    .post(&format!("http://{ok_addr}/ok"))
                    .send_form(&[("a", "b")])
            }
        })
        .unwrap();
        assert_eq!(resp.status(), 200);
        assert_eq!(attempts, 2);
        assert!(saw_fresh_retry);
        ok_handle.join().unwrap();
    }

    #[test]
    fn pre_upload_blocks_slim_thumbnails_and_pinning_mismatches_before_network() {
        use std::os::unix::io::AsRawFd;

        // Build a minimal valid Xiaomi slim JPEG (with {"sha1":"..."} EXIF UserComment)
        let orig_sha1 = "0123456789abcdef0123456789abcdef01234567";
        let comment = format!("ASCII\0\0\0{{\"sha1\":\"{orig_sha1}\"}}");
        let mut tiff = Vec::new();
        tiff.extend_from_slice(b"II");
        tiff.extend_from_slice(&42u16.to_le_bytes());
        tiff.extend_from_slice(&8u32.to_le_bytes());
        tiff.extend_from_slice(&1u16.to_le_bytes());
        tiff.extend_from_slice(&0x8769u16.to_le_bytes());
        tiff.extend_from_slice(&4u16.to_le_bytes());
        tiff.extend_from_slice(&1u32.to_le_bytes());
        tiff.extend_from_slice(&26u32.to_le_bytes());
        tiff.extend_from_slice(&0u32.to_le_bytes());
        tiff.extend_from_slice(&1u16.to_le_bytes());
        tiff.extend_from_slice(&0x9286u16.to_le_bytes());
        tiff.extend_from_slice(&7u16.to_le_bytes());
        tiff.extend_from_slice(&(comment.len() as u32).to_le_bytes());
        tiff.extend_from_slice(&44u32.to_le_bytes());
        tiff.extend_from_slice(&0u32.to_le_bytes());
        tiff.extend_from_slice(comment.as_bytes());
        let mut app1 = b"Exif\0\0".to_vec();
        app1.extend_from_slice(&tiff);
        let mut slim_jpeg = vec![0xFF, 0xD8, 0xFF, 0xE1];
        slim_jpeg.extend_from_slice(&((app1.len() + 2) as u16).to_be_bytes());
        slim_jpeg.extend_from_slice(&app1);
        slim_jpeg.extend_from_slice(&[0xFF, 0xD9]);

        let pid = std::process::id();
        let slim_path = std::env::temp_dir().join(format!("aether_slim_block_{pid}.jpg"));
        let normal_path = std::env::temp_dir().join(format!("aether_pin_check_{pid}.jpg"));
        fs::write(&slim_path, &slim_jpeg).unwrap();
        let normal_bytes = vec![
            0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x06, b'J', b'F', b'I', b'F', 0xFF, 0xDA, 0x00, 0x02,
            0xFF, 0xD9,
        ];
        fs::write(&normal_path, &normal_bytes).unwrap();
        let normal_summary = compute_kss_hashes_path(&normal_path, KSS_BLOCK_SIZE).unwrap();

        // Point base URL at an unreachable port — if any network call were attempted, we'd get NETWORK_ERROR
        let dead_port = {
            let tmp = TcpListener::bind("127.0.0.1:0").unwrap();
            tmp.local_addr().unwrap().port()
        };
        let cfg = RustSessionConfig {
            user_id: "1".into(),
            service_token: "tok".into(),
            i_mi_base_url: format!("http://127.0.0.1:{dead_port}"),
            list_gap_ms: 0,
        };

        // 1. Slim thumbnail MUST be blocked pre-network on all 4 upload entrypoints (code=10008, INVALID_PARAMS)
        let e1 = gallery_upload_file(&cfg, "1", "a.jpg", "image/jpeg", 0, 0, &slim_path, None, None)
            .unwrap_err();
        assert_eq!(e1.kind, "INVALID_PARAMS");
        assert_eq!(e1.code, 10008);

        let slim_file = File::open(&slim_path).unwrap();
        let e2 = gallery_upload_raw_fd(
            &cfg,
            "1",
            "a.jpg",
            "image/jpeg",
            0,
            0,
            slim_file.as_raw_fd(),
            None,
            None,
        )
        .unwrap_err();
        assert_eq!(e2.kind, "INVALID_PARAMS");
        assert_eq!(e2.code, 10008);

        let e3 = drive_upload_file(&cfg, "0", "a.jpg", "image/jpeg", 0, 0, &slim_path, None, None)
            .unwrap_err();
        assert_eq!(e3.kind, "INVALID_PARAMS");
        assert_eq!(e3.code, 10008);

        let e4 = drive_upload_raw_fd(
            &cfg,
            "0",
            "a.jpg",
            "image/jpeg",
            0,
            0,
            slim_file.as_raw_fd(),
            None,
            None,
        )
        .unwrap_err();
        assert_eq!(e4.kind, "INVALID_PARAMS");
        assert_eq!(e4.code, 10008);

        // 2. Size mismatch MUST be blocked pre-network with STORAGE_ERROR (50005)
        let e_sz_g = gallery_upload_file(
            &cfg,
            "1",
            "ok.jpg",
            "image/jpeg",
            0,
            0,
            &normal_path,
            Some(normal_summary.total_size + 1),
            None,
        )
        .unwrap_err();
        assert_eq!(e_sz_g.kind, "STORAGE_ERROR");
        assert_eq!(e_sz_g.code, 50005);

        let normal_file = File::open(&normal_path).unwrap();
        let e_sz_fd = drive_upload_raw_fd(
            &cfg,
            "0",
            "ok.jpg",
            "image/jpeg",
            0,
            0,
            normal_file.as_raw_fd(),
            Some(999_999),
            None,
        )
        .unwrap_err();
        assert_eq!(e_sz_fd.kind, "STORAGE_ERROR");
        assert_eq!(e_sz_fd.code, 50005);

        // 3. SHA-1 mismatch MUST be blocked pre-network with STORAGE_ERROR (50005)
        let wrong_sha1 = "ffffffffffffffffffffffffffffffffffffffff";
        let e_sha_g = gallery_upload_raw_fd(
            &cfg,
            "1",
            "ok.jpg",
            "image/jpeg",
            0,
            0,
            normal_file.as_raw_fd(),
            Some(normal_summary.total_size),
            Some(wrong_sha1),
        )
        .unwrap_err();
        assert_eq!(e_sha_g.kind, "STORAGE_ERROR");
        assert_eq!(e_sha_g.code, 50005);

        let e_sha_d = drive_upload_file(
            &cfg,
            "0",
            "ok.jpg",
            "image/jpeg",
            0,
            0,
            &normal_path,
            Some(normal_summary.total_size),
            Some(wrong_sha1),
        )
        .unwrap_err();
        assert_eq!(e_sha_d.kind, "STORAGE_ERROR");
        assert_eq!(e_sha_d.code, 50005);

        // 4. Matching size + uppercase SHA-1 passes verify_upload_pinning cleanly
        assert!(verify_upload_pinning(
            &normal_summary,
            Some(normal_summary.total_size),
            Some(&normal_summary.whole_sha1.to_ascii_uppercase())
        )
        .is_ok());

        let _ = fs::remove_file(&slim_path);
        let _ = fs::remove_file(&normal_path);
    }

    #[test]
    fn drive_rapid_dedup_rejects_deleted_and_fingerprint_mismatches() {
        use std::os::unix::io::AsRawFd;

        let local_sha1 = "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed"; // sha1("hello world")
        let local_size = 11u64;

        // 1. Valid active rapid-dedup (no sha1/size or matching sha1+size)
        let ok_minimal = serde_json::json!({ "exists": true, "id": "drv_1" });
        assert_eq!(
            validate_drive_rapid_dedup_response(&ok_minimal, local_sha1, local_size).unwrap(),
            "drv_1"
        );
        let ok_matching = serde_json::json!({
            "exists": true,
            "id": "drv_2",
            "deleted": false,
            "status": "normal",
            "sha1": local_sha1.to_ascii_uppercase(),
            "size": local_size,
            "fileInfo": { "sha1": local_sha1, "size": local_size, "deleted": false }
        });
        assert_eq!(
            validate_drive_rapid_dedup_response(&ok_matching, local_sha1, local_size).unwrap(),
            "drv_2"
        );
        let ok_empty_optional = serde_json::json!({
            "exists": true,
            "id": "drv_3",
            "sha1": "",
            "size": 0
        });
        assert_eq!(
            validate_drive_rapid_dedup_response(&ok_empty_optional, local_sha1, local_size).unwrap(),
            "drv_3"
        );

        // 2. Deleted / trashed at top-level or nested fileInfo / record -> MUST reject
        let deleted_cases = [
            serde_json::json!({ "exists": true, "id": "d1", "deleted": true }),
            serde_json::json!({ "exists": true, "id": "d2", "status": "deleted" }),
            serde_json::json!({ "exists": true, "id": "d3", "status": "trashed" }),
            serde_json::json!({ "exists": true, "id": "d4", "fileInfo": { "deleted": true } }),
            serde_json::json!({ "exists": true, "id": "d5", "fileInfo": { "status": "trashed" } }),
            serde_json::json!({ "exists": true, "id": "d6", "record": { "status": "deleted" } }),
        ];
        for case in &deleted_cases {
            let err = validate_drive_rapid_dedup_response(case, local_sha1, local_size).unwrap_err();
            assert_eq!(err.kind, "STORAGE_ERROR");
            assert_eq!(err.code, 50005);
            assert!(err.message.contains("状态或指纹与本地原件不一致"));
        }

        // 3. SHA-1 / size mismatch at top-level or nested fileInfo / record -> MUST reject
        let mismatch_cases = [
            serde_json::json!({
                "exists": true, "id": "m1",
                "sha1": "ffffffffffffffffffffffffffffffffffffffff", "size": local_size
            }),
            serde_json::json!({
                "exists": true, "id": "m2",
                "sha1": local_sha1, "size": 999
            }),
            serde_json::json!({
                "exists": true, "id": "m3",
                "fileInfo": { "sha1": "0000000000000000000000000000000000000000" }
            }),
            serde_json::json!({
                "exists": true, "id": "m4",
                "record": { "size": 42 }
            }),
        ];
        for case in &mismatch_cases {
            let err = validate_drive_rapid_dedup_response(case, local_sha1, local_size).unwrap_err();
            assert_eq!(err.kind, "STORAGE_ERROR");
            assert_eq!(err.code, 50005);
            assert!(err.message.contains("状态或指纹与本地原件不一致"));
        }

        // 4. End-to-end loopback check through drive_upload_bytes, drive_upload_file, and drive_upload_raw_fd
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let responses = vec![
            // drive_upload_bytes -> mismatched sha1 -> reject
            serde_json::json!({
                "code": 0,
                "data": { "exists": true, "id": "b1", "sha1": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "size": 11 }
            })
            .to_string(),
            // drive_upload_file -> deleted nested fileInfo -> reject
            serde_json::json!({
                "code": 0,
                "data": { "exists": true, "id": "f1", "fileInfo": { "status": "trashed", "sha1": local_sha1, "size": 11 } }
            })
            .to_string(),
            // drive_upload_raw_fd -> mismatched positive size -> reject
            serde_json::json!({
                "code": 0,
                "data": { "exists": true, "id": "fd1", "sha1": local_sha1, "size": 12345 }
            })
            .to_string(),
        ];
        let handle = std::thread::spawn(move || {
            for body in responses {
                if let Ok((mut stream, _)) = listener.accept() {
                    let mut req_buf = [0u8; 4096];
                    let _ = stream.read(&mut req_buf);
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = stream.write_all(resp.as_bytes());
                }
            }
        });

        let cfg = RustSessionConfig {
            user_id: "1".into(),
            service_token: "tok".into(),
            i_mi_base_url: format!("http://{addr}"),
            list_gap_ms: 0,
        };
        let pid = std::process::id();
        let tmp_path = std::env::temp_dir().join(format!("aether_drive_dedup_{pid}.txt"));
        fs::write(&tmp_path, b"hello world").unwrap();

        let err_bytes =
            drive_upload_bytes(&cfg, "0", "hello.txt", "text/plain", b"hello world").unwrap_err();
        assert_eq!(err_bytes.kind, "STORAGE_ERROR");
        assert_eq!(err_bytes.code, 50005);

        let err_file =
            drive_upload_file(&cfg, "0", "hello.txt", "text/plain", 0, 0, &tmp_path, None, None)
                .unwrap_err();
        assert_eq!(err_file.kind, "STORAGE_ERROR");
        assert_eq!(err_file.code, 50005);

        let tmp_file = File::open(&tmp_path).unwrap();
        let err_fd = drive_upload_raw_fd(
            &cfg,
            "0",
            "hello.txt",
            "text/plain",
            0,
            0,
            tmp_file.as_raw_fd(),
            None,
            None,
        )
        .unwrap_err();
        assert_eq!(err_fd.kind, "STORAGE_ERROR");
        assert_eq!(err_fd.code, 50005);

        handle.join().unwrap();
        let _ = fs::remove_file(&tmp_path);
    }
}
