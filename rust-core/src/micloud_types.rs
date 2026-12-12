use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use url::Url;

pub const START_PREFIX: &str = "&&&START&&&";
pub const MAX_SINGLE_FILE_BYTES: u64 = 4 * 1024 * 1024 * 1024;
pub const ROOT_FOLDER_ID: &str = "0";
pub const CAMERA_ALBUM_ID: &str = "1";
pub const CAMERA_ALBUM_NAME: &str = "Camera";

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustSessionConfig {
    pub user_id: String,
    pub service_token: String,
    #[serde(default = "default_imi_base_url")]
    pub i_mi_base_url: String,
    #[serde(default = "default_list_gap_ms")]
    pub list_gap_ms: u64,
}

impl std::fmt::Debug for RustSessionConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RustSessionConfig")
            .field("user_id", &self.user_id)
            .field("service_token", &"<redacted>")
            .field("i_mi_base_url", &self.i_mi_base_url)
            .field("list_gap_ms", &self.list_gap_ms)
            .finish()
    }
}

fn default_imi_base_url() -> String {
    "https://i.mi.com".to_string()
}

fn default_list_gap_ms() -> u64 {
    3200
}

#[derive(Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct RefreshedCookies {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub service_token: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub slh: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ph: Option<String>,
}

impl std::fmt::Debug for RefreshedCookies {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RefreshedCookies")
            .field("service_token", &self.service_token.as_ref().map(|_| "<redacted>"))
            .field("slh", &self.slh.as_ref().map(|_| "<redacted>"))
            .field("ph", &self.ph.as_ref().map(|_| "<redacted>"))
            .finish()
    }
}

impl RefreshedCookies {
    pub fn is_empty(&self) -> bool {
        self.service_token.is_none() && self.slh.is_none() && self.ph.is_none()
    }

    pub fn merge(&mut self, other: RefreshedCookies) {
        if other.service_token.is_some() {
            self.service_token = other.service_token;
        }
        if other.slh.is_some() {
            self.slh = other.slh;
        }
        if other.ph.is_some() {
            self.ph = other.ph;
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustCloudQuota {
    pub total_bytes: i64,
    pub used_bytes: i64,
    pub drive_used_bytes: i64,
    pub gallery_used_bytes: i64,
    pub e2ee_enabled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustCloudItem {
    pub id: String,
    pub parent_id: String,
    pub name: String,
    pub wire_type: String,
    pub size_bytes: i64,
    pub sha1: Option<String>,
    pub extension: Option<String>,
    pub create_time_ms: i64,
    pub modify_time_ms: i64,
    pub local_create_time_ms: Option<i64>,
    pub local_modify_time_ms: Option<i64>,
    pub revision: Option<String>,
    pub thumbnail_url: Option<String>,
    pub mime_type: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustCloudListPage {
    pub items: Vec<RustCloudItem>,
    pub has_more: bool,
    pub total_count: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustDownloadSpec {
    pub url: String,
    pub post_form_meta: Option<String>,
    pub expire_at_ms: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustFileDetailResult {
    pub item: RustCloudItem,
    pub spec: RustDownloadSpec,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustDownloadFileResult {
    pub bytes_written: u64,
    pub sha1: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustUploadResult {
    pub file_id: String,
    pub rapid_uploaded: bool,
    pub sha1: String,
    pub size_bytes: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustDeleteTarget {
    pub id: String,
    pub wire_type: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustBatchFailure {
    pub record_id: String,
    pub err_code: i32,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustBatchOpResult {
    pub succeeded_ids: Vec<String>,
    pub failures: Vec<RustBatchFailure>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustTrashItem {
    pub id: String,
    pub name: String,
    pub size_bytes: i64,
    pub wire_type: String,
    pub extension: Option<String>,
    pub modify_time_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustTrashPage {
    pub items: Vec<RustTrashItem>,
    pub has_more: bool,
    pub next_cursor: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RustVerifyGalleryResult {
    pub file_id: String,
    pub download_url: String,
    pub post_form_meta: Option<String>,
    pub remote_size_bytes: Option<i64>,
    pub expire_at_ms: Option<i64>,
}

#[derive(Debug, Clone)]
pub struct MiCloudError {
    pub kind: &'static str,
    pub code: i32,
    pub message: String,
}

impl MiCloudError {
    pub fn unauthorized(msg: impl Into<String>) -> Self {
        Self { kind: "UNAUTHORIZED", code: 401, message: msg.into() }
    }
    pub fn e2ee_unsupported(msg: impl Into<String>) -> Self {
        Self { kind: "E2EE_UNSUPPORTED", code: 403, message: msg.into() }
    }
    pub fn not_found(msg: impl Into<String>) -> Self {
        Self { kind: "NOT_FOUND", code: 11002, message: msg.into() }
    }
    pub fn invalid_name(msg: impl Into<String>) -> Self {
        Self { kind: "INVALID_NAME", code: 10002, message: msg.into() }
    }
    pub fn invalid_params(msg: impl Into<String>, code: i32) -> Self {
        Self { kind: "INVALID_PARAMS", code, message: msg.into() }
    }
    pub fn name_conflict(msg: impl Into<String>) -> Self {
        Self { kind: "NAME_CONFLICT", code: 11005, message: msg.into() }
    }
    pub fn file_too_large() -> Self {
        Self {
            kind: "FILE_TOO_LARGE",
            code: 10008,
            message: "小米云盘单文件上限为 4 GB".to_string(),
        }
    }
    pub fn storage_error(msg: impl Into<String>, code: i32) -> Self {
        Self { kind: "STORAGE_ERROR", code, message: msg.into() }
    }
    pub fn network_error(msg: impl Into<String>) -> Self {
        Self { kind: "NETWORK_ERROR", code: -1, message: msg.into() }
    }
    pub fn api_error(code: i32, msg: impl Into<String>) -> Self {
        Self { kind: "API_ERROR", code, message: msg.into() }
    }
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct JniEnvelope<T: Serialize> {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<T>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub refreshed_cookies: Option<RefreshedCookies>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub code: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

impl<T: Serialize> JniEnvelope<T> {
    pub fn ok(data: T, cookies: RefreshedCookies) -> String {
        let env = Self {
            ok: true,
            data: Some(data),
            refreshed_cookies: if cookies.is_empty() { None } else { Some(cookies) },
            kind: None,
            code: None,
            message: None,
        };
        serde_json::to_string(&env).unwrap_or_else(|_| r#"{"ok":false,"kind":"API_ERROR","code":-1,"message":"serialize error"}"#.to_string())
    }

    pub fn err(err: MiCloudError) -> String {
        Self::err_with_cookies(err, RefreshedCookies::default())
    }

    pub fn err_with_cookies(err: MiCloudError, cookies: RefreshedCookies) -> String {
        let env = JniEnvelope::<serde_json::Value> {
            ok: false,
            data: None,
            refreshed_cookies: if cookies.is_empty() { None } else { Some(cookies) },
            kind: Some(err.kind.to_string()),
            code: Some(err.code),
            message: Some(err.message),
        };
        serde_json::to_string(&env).unwrap_or_else(|_| r#"{"ok":false,"kind":"API_ERROR","code":-1,"message":"serialize error"}"#.to_string())
    }
}

pub fn strip_start_prefix(raw: &str) -> &str {
    let trimmed = raw.trim_start();
    trimmed
        .strip_prefix(START_PREFIX)
        .map(str::trim_start)
        .unwrap_or(trimmed)
}

pub fn parse_mi_json(raw: &str) -> Result<Value, MiCloudError> {
    let cleaned = strip_start_prefix(raw);
    if cleaned.is_empty() {
        return Err(MiCloudError::api_error(-1, "服务端返回空响应"));
    }
    let val: Value = serde_json::from_str(cleaned)
        .map_err(|e| MiCloudError::api_error(-1, format!("解析服务端 JSON 失败: {e}")))?;
    if !val.is_object() {
        return Err(MiCloudError::api_error(-1, "服务端响应不是 JSON 对象"));
    }
    Ok(val)
}

pub fn unwrap_jsonp_to_object(raw: &str) -> Result<Value, MiCloudError> {
    let start = raw
        .find('{')
        .ok_or_else(|| MiCloudError::storage_error("无法解析云端 JSONP 下载响应格式", 50005))?;
    let end = raw
        .rfind('}')
        .ok_or_else(|| MiCloudError::storage_error("无法解析云端 JSONP 下载响应格式", 50005))?;
    if end <= start {
        return Err(MiCloudError::storage_error("无法解析云端 JSONP 下载响应格式", 50005));
    }
    parse_mi_json(&raw[start..=end])
}

pub fn val_id(obj: &Value, key: &str) -> Option<String> {
    match obj.get(key)? {
        Value::String(s) if !s.is_empty() => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

pub fn val_str<'a>(obj: &'a Value, key: &str) -> Option<&'a str> {
    match obj.get(key)? {
        Value::String(s) if !s.is_empty() => Some(s.as_str()),
        _ => None,
    }
}

pub fn val_i64(obj: &Value, key: &str) -> Option<i64> {
    match obj.get(key)? {
        Value::Number(n) => n.as_i64().or_else(|| n.as_u64().map(|u| u as i64)),
        Value::String(s) => s.trim().parse::<i64>().ok(),
        _ => None,
    }
}

pub fn val_i32(obj: &Value, key: &str) -> Option<i32> {
    val_i64(obj, key).and_then(|v| i32::try_from(v).ok())
}

pub fn val_bool(obj: &Value, key: &str) -> Option<bool> {
    match obj.get(key)? {
        Value::Bool(b) => Some(*b),
        Value::String(s) => match s.trim().to_ascii_lowercase().as_str() {
            "true" | "1" => Some(true),
            "false" | "0" => Some(false),
            _ => None,
        },
        Value::Number(n) => n.as_i64().map(|v| v != 0),
        _ => None,
    }
}

pub fn parse_valid_set_cookies(headers: &[&str]) -> RefreshedCookies {
    let mut map: HashMap<String, String> = HashMap::new();
    for header in headers {
        let parts: Vec<&str> = header.split(';').collect();
        if parts.is_empty() {
            continue;
        }
        let kv = parts[0].trim();
        let Some(eq_idx) = kv.find('=') else { continue };
        if eq_idx == 0 {
            continue;
        }
        let name = kv[..eq_idx].trim();
        let value = kv[eq_idx + 1..].trim().trim_matches('"');
        let is_cleared = parts.iter().skip(1).any(|attr| {
            let t = attr.trim().to_ascii_lowercase();
            t == "max-age=0" || t.starts_with("max-age=-")
        });
        if !is_cleared && !value.is_empty() && !value.eq_ignore_ascii_case("EXPIRED") {
            map.insert(name.to_string(), value.to_string());
        }
    }
    RefreshedCookies {
        service_token: map.remove("serviceToken"),
        slh: map.remove("i.mi.com_slh"),
        ph: map.remove("i.mi.com_ph"),
    }
}

pub(crate) fn is_loopback_host(host: &str) -> bool {
    matches!(host, "127.0.0.1" | "localhost" | "::1" | "[::1]")
}

pub fn should_attach_mi_cookies(target_url: &str, i_mi_base_url: &str) -> bool {
    let Ok(target) = Url::parse(target_url) else {
        return false;
    };
    let Some(host) = target.host_str() else {
        return false;
    };
    let host_lower = host.to_ascii_lowercase();
    let scheme = target.scheme();

    if scheme == "https" && (host_lower == "i.mi.com" || host_lower.ends_with(".i.mi.com")) {
        return true;
    }

    let Ok(base) = Url::parse(i_mi_base_url.trim_end_matches('/')) else {
        return false;
    };
    let Some(base_host) = base.host_str() else {
        return false;
    };
    if !base_host.eq_ignore_ascii_case(&host_lower)
        || target.port_or_known_default() != base.port_or_known_default()
        || scheme != base.scheme()
    {
        return false;
    }
    // Allow exact base match over HTTPS, or over HTTP strictly on loopback (unit tests).
    scheme == "https" || (scheme == "http" && is_loopback_host(&host_lower))
}

/// Validates a cloud file/folder/record/trash ID before interpolating into URL paths or queries.
pub fn validate_cloud_id(id: &str, field_name: &str) -> Result<(), MiCloudError> {
    if id.is_empty() || id.len() > 256 {
        return Err(MiCloudError::invalid_params(
            format!("{field_name} 不能为空或过长"),
            10016,
        ));
    }
    if id == "." || id == ".." || id.contains("..") {
        return Err(MiCloudError::invalid_params(
            format!("{field_name} 包含非法路径片段"),
            10016,
        ));
    }
    if id.chars().any(|c| {
        c.is_control()
            || c.is_whitespace()
            || matches!(c, '/' | '\\' | '?' | '#' | '%' | '&')
    }) {
        return Err(MiCloudError::invalid_params(
            format!("{field_name} 包含非法字符"),
            10016,
        ));
    }
    Ok(())
}

/// Validates a Xiaomi Drive file/folder name matching Kotlin `MiDriveNameRules`.
pub fn validate_drive_name(name: &str) -> Result<(), MiCloudError> {
    if name.trim().is_empty() {
        return Err(MiCloudError::invalid_name("名称不能为空"));
    }
    if name.starts_with(' ') || name.ends_with(' ') {
        return Err(MiCloudError::invalid_name("名称首尾不能包含空格"));
    }
    if name.chars().count() > 200 || name.len() > 380 {
        return Err(MiCloudError::invalid_name("名称长度不能超过 200 个字符或 380 字节"));
    }
    if matches!(name, "." | ".." | "...") {
        return Err(MiCloudError::invalid_name("名称不能为 . / .. / ..."));
    }
    if name.chars().any(|c| {
        c.is_control() || matches!(c, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|')
    }) {
        return Err(MiCloudError::invalid_name("名称包含非法字符"));
    }
    Ok(())
}

/// Strips query strings and fragments from any `http://` or `https://` URLs embedded inside an
/// error message so signed KSS/CDN tokens (`?i=...&s=...`) never leak into UI toasts or logs.
pub fn sanitize_url_for_log(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(pos) = rest.find("http://").or_else(|| rest.find("https://")) {
        // Pick whichever scheme appears earliest in `rest`.
        let start = match (rest.find("http://"), rest.find("https://")) {
            (Some(a), Some(b)) => a.min(b),
            _ => pos,
        };
        out.push_str(&rest[..start]);
        let url_tail = &rest[start..];
        let end = url_tail
            .find(|c: char| c.is_whitespace() || matches!(c, ')' | ']' | '"' | '\'' | ',' | ';'))
            .unwrap_or(url_tail.len());
        let token = &url_tail[..end];
        if let Some(q) = token.find(|c| c == '?' || c == '#') {
            out.push_str(&token[..q]);
            out.push_str("?<redacted>");
        } else {
            out.push_str(token);
        }
        rest = &url_tail[end..];
    }
    out.push_str(rest);
    out
}

pub fn is_e2ee_status_enabled(status: Option<&str>) -> bool {
    let Some(raw) = status else { return false };
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return false;
    }
    !matches!(
        trimmed.to_ascii_lowercase().as_str(),
        "close" | "closed" | "false" | "off" | "disabled"
    )
}

pub fn extract_used_detail_bytes(used_detail: Option<&Value>, key: &str) -> i64 {
    let Some(Value::Object(map)) = used_detail else {
        return 0;
    };
    let elem = map.get(key).or_else(|| {
        map.iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(key))
            .map(|(_, v)| v)
    });
    let Some(elem) = elem else { return 0 };
    match elem {
        Value::Object(_) => val_i64(elem, "size").unwrap_or(0),
        Value::Number(n) => n.as_i64().unwrap_or(0),
        Value::String(s) => s.trim().parse::<i64>().unwrap_or(0),
        _ => 0,
    }
}

pub fn map_micloud_error(code: i32, json: &Value) -> MiCloudError {
    let raw_msg = val_str(json, "reason")
        .or_else(|| val_str(json, "description"))
        .or_else(|| val_str(json, "message"))
        .map(str::to_string)
        .unwrap_or_else(|| format!("小米云接口返回错误 (code={code})"));

    let message = if raw_msg.to_ascii_lowercase().contains("status is not custom") {
        format!(
            "该照片在小米云端已被移入回收站（{raw_msg}），请先在手机自带小米相册「最近删除」中恢复后再下载原图"
        )
    } else {
        raw_msg
    };

    match code {
        401 => MiCloudError::unauthorized(message),
        10002 => MiCloudError::invalid_name(message),
        10008 | 10011 | 10016 => MiCloudError::invalid_params(message, code),
        11002 => MiCloudError::not_found(message),
        11005 => MiCloudError::name_conflict(message),
        50005 => MiCloudError::storage_error(message, code),
        _ => MiCloudError::api_error(code, message),
    }
}

pub fn sanitize_file_name(name: &str) -> String {
    let replaced: String = name
        .trim()
        .chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' | '\0' | '\r' | '\n' => '_',
            _ => c,
        })
        .collect();
    let trimmed = replaced.trim_matches('.').trim();
    if trimmed.is_empty() {
        "untitled".to_string()
    } else {
        trimmed.chars().take(180).collect()
    }
}

pub fn extract_extension(file_name: &str) -> Option<String> {
    let dot = file_name.rfind('.')?;
    if dot == 0 || dot >= file_name.len() - 1 {
        return None;
    }
    let ext = file_name[dot + 1..].to_ascii_lowercase();
    if ext.is_empty() { None } else { Some(ext) }
}

pub fn infer_extension_from_mime(mime: Option<&str>, is_video: bool) -> Option<String> {
    let m = mime
        .map(|s| s.split(';').next().unwrap_or("").trim().to_ascii_lowercase());
    match m.as_deref() {
        Some("image/jpeg") | Some("image/jpg") => Some("jpg".to_string()),
        Some("image/png") => Some("png".to_string()),
        Some("image/webp") => Some("webp".to_string()),
        Some("image/gif") => Some("gif".to_string()),
        Some("image/heic") => Some("heic".to_string()),
        Some("image/heif") => Some("heif".to_string()),
        Some("image/bmp") => Some("bmp".to_string()),
        Some("image/x-adobe-dng") | Some("image/dng") => Some("dng".to_string()),
        Some("video/mp4") => Some("mp4".to_string()),
        Some("video/quicktime") => Some("mov".to_string()),
        Some("video/x-matroska") => Some("mkv".to_string()),
        Some("video/webm") => Some("webm".to_string()),
        Some("video/3gpp") => Some("3gp".to_string()),
        _ => if is_video { Some("mp4".to_string()) } else { None },
    }
}

pub fn infer_mime_from_extension(ext: Option<&str>, is_video: bool) -> String {
    match ext.map(|s| s.to_ascii_lowercase()).as_deref() {
        Some("jpg") | Some("jpeg") => "image/jpeg",
        Some("png") => "image/png",
        Some("webp") => "image/webp",
        Some("gif") => "image/gif",
        Some("heic") => "image/heic",
        Some("heif") => "image/heif",
        Some("bmp") => "image/bmp",
        Some("dng") => "image/x-adobe-dng",
        Some("mp4") | Some("m4v") => "video/mp4",
        Some("mov") => "video/quicktime",
        Some("mkv") => "video/x-matroska",
        Some("webm") => "video/webm",
        Some("3gp") => "video/3gpp",
        _ => if is_video { "video/mp4" } else { "image/jpeg" },
    }
    .to_string()
}

pub fn parse_gallery_album_item(obj: &Value) -> Option<RustCloudItem> {
    let id = val_id(obj, "id").or_else(|| val_id(obj, "albumId"))?;
    let raw_name = val_str(obj, "name").or_else(|| val_str(obj, "albumName"));
    let resolved_name = match raw_name {
        Some(n) => n.to_string(),
        None if id == CAMERA_ALBUM_ID => CAMERA_ALBUM_NAME.to_string(),
        None if id == "2" => "Screenshots".to_string(),
        None => format!("Album_{id}"),
    };
    let create_time_ms = val_i64(obj, "createTime")
        .or_else(|| val_i64(obj, "dateTaken"))
        .unwrap_or(0);
    let modify_time_ms = val_i64(obj, "dateModified")
        .or_else(|| val_i64(obj, "modifyTime"))
        .or_else(|| val_i64(obj, "lastUpdateTime"))
        .unwrap_or(create_time_ms);

    Some(RustCloudItem {
        id,
        parent_id: ROOT_FOLDER_ID.to_string(),
        name: resolved_name,
        wire_type: "folder".to_string(),
        size_bytes: 0,
        sha1: None,
        extension: None,
        create_time_ms,
        modify_time_ms,
        local_create_time_ms: None,
        local_modify_time_ms: None,
        revision: None,
        thumbnail_url: None,
        mime_type: None,
    })
}

pub fn parse_gallery_media_item(
    obj: &Value,
    fallback_parent_id: &str,
    i_mi_base_url: &str,
) -> Option<RustCloudItem> {
    let id = val_id(obj, "id")?;
    let is_video = val_str(obj, "type")
        .map(|t| t.eq_ignore_ascii_case("video"))
        .unwrap_or(false);
    let wire_type = if is_video { "video" } else { "pic" }.to_string();

    let raw_mime = val_str(obj, "mimeType");
    let ext_from_mime = infer_extension_from_mime(raw_mime, is_video);
    let default_ext = ext_from_mime
        .as_deref()
        .unwrap_or(if is_video { "mp4" } else { "jpg" });

    let name = if let Some(fnm) = val_str(obj, "fileName") {
        fnm.to_string()
    } else if let Some(title) = val_str(obj, "title") {
        if title.contains('.') {
            title.to_string()
        } else {
            format!("{title}.{default_ext}")
        }
    } else {
        format!("media_{id}.{default_ext}")
    };

    let extension = extract_extension(&name).or(ext_from_mime);
    let mime_type = raw_mime
        .map(str::to_string)
        .unwrap_or_else(|| infer_mime_from_extension(extension.as_deref(), is_video));

    let resolved_parent = val_id(obj, "albumId")
        .or_else(|| val_id(obj, "groupId"))
        .unwrap_or_else(|| {
            if fallback_parent_id.is_empty() {
                CAMERA_ALBUM_ID.to_string()
            } else {
                fallback_parent_id.to_string()
            }
        });

    let size_bytes = val_i64(obj, "size").unwrap_or(0);
    let sha1 = val_str(obj, "sha1")
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());

    let date_taken = val_i64(obj, "dateTaken");
    let sort_time = val_i64(obj, "sortTime");
    let create_time = val_i64(obj, "createTime");
    let date_modified = val_i64(obj, "dateModified").or_else(|| val_i64(obj, "modifyTime"));

    let create_time_ms = create_time.or(date_taken).or(sort_time).unwrap_or(0);
    let modify_time_ms = date_modified
        .or(sort_time)
        .or(date_taken)
        .unwrap_or(create_time_ms);
    let local_create_time_ms = date_taken.or(sort_time).or(create_time);
    let local_modify_time_ms = date_modified.or(local_create_time_ms);
    let revision = val_id(obj, "tag").or_else(|| val_id(obj, "revision"));
    let thumbnail_url = extract_gallery_thumb_url(obj, i_mi_base_url);

    Some(RustCloudItem {
        id,
        parent_id: resolved_parent,
        name,
        wire_type,
        size_bytes,
        sha1,
        extension,
        create_time_ms,
        modify_time_ms,
        local_create_time_ms,
        local_modify_time_ms,
        revision,
        thumbnail_url,
        mime_type: Some(mime_type),
    })
}

fn extract_gallery_thumb_url(obj: &Value, i_mi_base_url: &str) -> Option<String> {
    let thumb_info = obj.get("thumbnailInfo");
    let big_info = obj.get("bigThumbnailInfo");
    let candidates = [
        thumb_info.and_then(|v| val_str(v, "url")),
        thumb_info.and_then(|v| val_str(v, "data")),
        big_info.and_then(|v| val_str(v, "url")),
        big_info.and_then(|v| val_str(v, "data")),
        val_str(obj, "thumbnail"),
    ];
    for c in candidates.into_iter().flatten() {
        let trimmed = c.trim();
        if trimmed.is_empty() {
            continue;
        }
        let lower = trimmed.to_ascii_lowercase();
        if lower.starts_with("http://") || lower.starts_with("https://") || lower.starts_with("data:") {
            return Some(trimmed.to_string());
        }
        if trimmed.starts_with("//") {
            return Some(format!("https:{trimmed}"));
        }
        if trimmed.starts_with('/')
            && !trimmed.starts_with("/9j/")
            && trimmed.len() > 1
            && trimmed.as_bytes()[1].is_ascii_alphabetic()
        {
            return Some(format!("{}{trimmed}", i_mi_base_url.trim_end_matches('/')));
        }
    }
    None
}

pub fn parse_drive_cloud_item(obj: &Value, fallback_parent_id: &str) -> RustCloudItem {
    let id = val_id(obj, "id").unwrap_or_default();
    let parent_id = val_id(obj, "parentId").unwrap_or_else(|| fallback_parent_id.to_string());
    let name = val_str(obj, "name").unwrap_or_default().to_string();
    let wire_type = val_str(obj, "type")
        .unwrap_or("other")
        .to_ascii_lowercase();
    let size_bytes = val_i64(obj, "size").unwrap_or(0);
    let sha1 = val_str(obj, "sha1")
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty());
    let extension = val_str(obj, "label")
        .map(str::to_string)
        .or_else(|| extract_extension(&name));
    let create_time_ms = val_i64(obj, "createTime").unwrap_or(0);
    let modify_time_ms = val_i64(obj, "modifyTime").unwrap_or(create_time_ms);
    let local_create_time_ms = val_i64(obj, "localCreateTime");
    let local_modify_time_ms = val_i64(obj, "localModifyTime");
    let revision = val_id(obj, "revision");
    let mime_type = val_str(obj, "mimeType").map(str::to_string);

    RustCloudItem {
        id,
        parent_id,
        name,
        wire_type,
        size_bytes,
        sha1,
        extension,
        create_time_ms,
        modify_time_ms,
        local_create_time_ms,
        local_modify_time_ms,
        revision,
        thumbnail_url: None,
        mime_type,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_set_cookies_with_base64_equals() {
        let headers = [
            "serviceToken=abc==def=; Path=/; HttpOnly",
            "i.mi.com_slh=slh123; Path=/",
            "expiredKey=EXPIRED; Max-Age=0",
        ];
        let parsed = parse_valid_set_cookies(&headers);
        assert_eq!(parsed.service_token.as_deref(), Some("abc==def="));
        assert_eq!(parsed.slh.as_deref(), Some("slh123"));
        assert_eq!(parsed.ph, None);
    }

    #[test]
    fn translates_status_is_not_custom_error() {
        let j = serde_json::json!({ "code": 50005, "reason": "status is not custom" });
        let err = map_micloud_error(50005, &j);
        assert_eq!(err.kind, "STORAGE_ERROR");
        assert!(err.message.contains("最近删除"));
    }

    #[test]
    fn cookie_domain_guard_protects_external_cdn_and_cleartext() {
        assert!(should_attach_mi_cookies("https://i.mi.com/gallery/storage", "https://i.mi.com"));
        assert!(should_attach_mi_cookies("https://cdn.i.mi.com/thumb.jpg", "https://i.mi.com"));
        assert!(!should_attach_mi_cookies("http://i.mi.com/gallery/storage", "https://i.mi.com"));
        assert!(!should_attach_mi_cookies("https://evil.mi.com/steal", "https://i.mi.com"));
        assert!(!should_attach_mi_cookies("https://kss.ksyun.com/download?sig=1", "https://i.mi.com"));
        assert!(should_attach_mi_cookies("http://127.0.0.1:8080/gallery", "http://127.0.0.1:8080"));
    }

    #[test]
    fn debug_redacts_tokens_and_url_sanitizer_strips_queries() {
        let cfg = RustSessionConfig {
            user_id: "12345".into(),
            service_token: "SUPER_SECRET_TOKEN".into(),
            i_mi_base_url: "https://i.mi.com".into(),
            list_gap_ms: 0,
        };
        let dbg = format!("{cfg:?}");
        assert!(!dbg.contains("SUPER_SECRET_TOKEN"));
        assert!(dbg.contains("<redacted>"));

        let err = "https://c3.xmssmc.mws.xiaomi.net/obj/abc?i=123&s=SECRET_SIG: Connection Failed";
        let sanitized = sanitize_url_for_log(err);
        assert!(!sanitized.contains("SECRET_SIG"));
        assert!(sanitized.contains("https://c3.xmssmc.mws.xiaomi.net/obj/abc?<redacted>"));
    }

    #[test]
    fn validates_cloud_ids_and_drive_names() {
        assert!(validate_cloud_id("1234567890", "fileId").is_ok());
        assert!(validate_cloud_id("../etc/passwd", "fileId").is_err());
        assert!(validate_cloud_id("id?foo=bar", "fileId").is_err());
        assert!(validate_cloud_id("", "fileId").is_err());

        assert!(validate_drive_name("IMG_20261211.jpg").is_ok());
        assert!(validate_drive_name("dot.").is_ok());
        assert!(validate_drive_name("..").is_err());
        assert!(validate_drive_name("...").is_err());
        assert!(validate_drive_name("a/b.jpg").is_err());
        assert!(validate_drive_name(" trailing ").is_err());
        assert!(validate_drive_name(&"中".repeat(130)).is_err()); // 390 UTF-8 bytes > 380
    }
}
