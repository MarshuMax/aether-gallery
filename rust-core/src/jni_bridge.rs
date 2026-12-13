use crate::exif_parser::{self, SlimDetectResult};
use crate::hasher;
use crate::micloud_http;
use crate::micloud_types::*;
use crate::native_fs;
use crate::ENGINE_VERSION;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, Ordering};

static NEEDS_GC_TEMP_SWEEP: AtomicBool = AtomicBool::new(false);

fn get_string(env: &mut JNIEnv, s: JString) -> Result<String, MiCloudError> {
    if s.is_null() {
        return Err(MiCloudError::invalid_params("JNI string is null", 10008));
    }
    env.get_string(&s)
        .map(Into::into)
        .map_err(|e| MiCloudError::invalid_params(format!("JNI string error: {e}"), 10008))
}

fn get_optional_trimmed_string(
    env: &mut JNIEnv,
    s: JString,
) -> Result<Option<String>, MiCloudError> {
    if s.is_null() {
        return Ok(None);
    }
    let raw = get_string(env, s)?;
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        Ok(None)
    } else {
        Ok(Some(trimmed.to_string()))
    }
}

fn new_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn parse_session(env: &mut JNIEnv, session_json: JString) -> Result<RustSessionConfig, MiCloudError> {
    let raw = get_string(env, session_json)?;
    serde_json::from_str(&raw)
        .map_err(|e| MiCloudError::invalid_params(format!("解析会话 JSON 失败: {e}"), 10008))
}

fn jni_json_call<F>(env: &mut JNIEnv, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv) -> Result<String, MiCloudError>,
{
    let result = catch_unwind(AssertUnwindSafe(|| f(env)));
    let payload = match result {
        Ok(Ok(json_str)) => json_str,
        Ok(Err(err)) => JniEnvelope::<serde_json::Value>::err(err),
        Err(_) => JniEnvelope::<serde_json::Value>::err(MiCloudError::api_error(
            -1,
            "Rust 原生引擎内部异常（已安全拦截，未导致闪退）",
        )),
    };
    new_jstring(env, &payload)
}

fn encode_tristate(res: SlimDetectResult) -> Option<String> {
    match res {
        SlimDetectResult::Found(sha1) => Some(format!("FOUND:{sha1}")),
        SlimDetectResult::NoneParsed => Some("NONE".to_string()),
        SlimDetectResult::Unsupported => None,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeEngineVersion(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| new_jstring(&mut env, ENGINE_VERSION)))
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeSha1FilePath(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(p) = get_string(&mut env, path) else {
            return std::ptr::null_mut();
        };
        match hasher::sha1_file_path(&p) {
            Ok(hex) => new_jstring(&mut env, &hex),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeSha1Fd(
    mut env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| match hasher::sha1_raw_fd(fd) {
        Ok(hex) => new_jstring(&mut env, &hex),
        Err(_) => std::ptr::null_mut(),
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDetectSlimSha1Path(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(p) = get_string(&mut env, path) else {
            return std::ptr::null_mut();
        };
        match exif_parser::detect_slim_sha1_path(&p) {
            Some(hex) => new_jstring(&mut env, &hex),
            None => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDetectSlimSha1Fd(
    mut env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        match exif_parser::detect_slim_sha1_raw_fd(fd) {
            Some(hex) => new_jstring(&mut env, &hex),
            None => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDetectSlimSha1PathTriState(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(p) = get_string(&mut env, path) else {
            return std::ptr::null_mut();
        };
        match encode_tristate(exif_parser::detect_slim_sha1_path_tristate(&p)) {
            Some(s) => new_jstring(&mut env, &s),
            None => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDetectSlimSha1FdTriState(
    mut env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        match encode_tristate(exif_parser::detect_slim_sha1_raw_fd_tristate(fd)) {
            Some(s) => new_jstring(&mut env, &s),
            None => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeReleaseHideTruncateUnlink(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(p) = get_string(&mut env, path) else {
            return -1;
        };
        match native_fs::release_file_hide_truncate_unlink(&p) {
            Ok(outcome) => {
                if outcome.needs_sweep {
                    NEEDS_GC_TEMP_SWEEP.store(true, Ordering::Release);
                }
                outcome.freed_bytes as jlong
            }
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeSweepStaleGcTempsIfNeeded(
    mut env: JNIEnv,
    _class: JClass,
    dir_path: JString,
    force: jboolean,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if force != JNI_TRUE && !NEEDS_GC_TEMP_SWEEP.swap(false, Ordering::AcqRel) {
            return 0;
        }
        let Ok(dir) = get_string(&mut env, dir_path) else {
            return 0;
        };
        native_fs::sweep_stale_gc_temps(&dir) as jint
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeRestoreInPlace(
    mut env: JNIEnv,
    _class: JClass,
    target_path: JString,
    source_path: JString,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let (Ok(dst), Ok(src)) = (
            get_string(&mut env, target_path),
            get_string(&mut env, source_path),
        ) else {
            return JNI_FALSE;
        };
        if native_fs::restore_file_in_place(&dst, &src).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }))
    .unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeResetGallerySessionState(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        micloud_http::reset_gallery_prepare_state();
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeInvalidateGalleryPrepareKeepRateLimit(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        micloud_http::invalidate_gallery_prepare_keep_rate_limit();
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeUpdateGallerySessionToken(
    mut env: JNIEnv,
    _class: JClass,
    user_id: JString,
    service_token: JString,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let (Ok(uid), Ok(tok)) = (
            get_string(&mut env, user_id),
            get_string(&mut env, service_token),
        ) {
            micloud_http::update_gallery_session_token(&uid, &tok);
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeGetQuota(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let (q, ck) = micloud_http::get_quota(&cfg)?;
        Ok(JniEnvelope::ok(q, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeListChildren(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    parent_id: JString,
    page_no: jint,
    limit: jint,
    folders_only: jboolean,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let parent = get_string(env, parent_id)?;
        let (page, ck) = if is_gallery_mode == JNI_TRUE {
            micloud_http::gallery_list_children(&cfg, &parent, page_no, limit, folders_only == JNI_TRUE)?
        } else {
            micloud_http::drive_list_children(&cfg, &parent, page_no, limit, folders_only == JNI_TRUE)?
        };
        Ok(JniEnvelope::ok(page, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeCreateOrGetFolder(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    parent_id: JString,
    name: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let parent = get_string(env, parent_id)?;
        let folder_name = get_string(env, name)?;
        let (id, ck) = if is_gallery_mode == JNI_TRUE {
            micloud_http::gallery_create_or_get_album(&cfg, &folder_name)?
        } else {
            micloud_http::drive_create_folder(&cfg, &parent, &folder_name)?
        };
        Ok(JniEnvelope::ok(id, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeGetFileDetail(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    file_id: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let fid = get_string(env, file_id)?;
        if is_gallery_mode == JNI_TRUE {
            match micloud_http::gallery_verify_file(&cfg, &fid) {
                Ok((verified, ck)) => {
                    let detail = RustFileDetailResult {
                        item: RustCloudItem {
                            id: fid.clone(),
                            parent_id: CAMERA_ALBUM_ID.to_string(),
                            name: format!("media_{fid}"),
                            wire_type: "pic".to_string(),
                            size_bytes: verified.remote_size_bytes.unwrap_or(0),
                            sha1: None,
                            extension: None,
                            create_time_ms: 0,
                            modify_time_ms: 0,
                            local_create_time_ms: None,
                            local_modify_time_ms: None,
                            revision: None,
                            thumbnail_url: None,
                            mime_type: None,
                        },
                        spec: RustDownloadSpec {
                            url: verified.download_url,
                            post_form_meta: verified.post_form_meta,
                            expire_at_ms: verified.expire_at_ms,
                        },
                    };
                    Ok(JniEnvelope::ok(Some(detail), ck))
                }
                Err(e) if e.kind == "NOT_FOUND" => Ok(JniEnvelope::ok(
                    Option::<RustFileDetailResult>::None,
                    RefreshedCookies::default(),
                )),
                Err(e) => Err(e),
            }
        } else {
            let (detail_opt, ck) = micloud_http::drive_get_file_detail(&cfg, &fid)?;
            Ok(JniEnvelope::ok(detail_opt, ck))
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeResolveDownloadSpec(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    file_id: JString,
    prefer_post_fallback: jboolean,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let fid = get_string(env, file_id)?;
        let (spec, ck) = if is_gallery_mode == JNI_TRUE {
            micloud_http::gallery_resolve_download_spec(&cfg, &fid)?
        } else {
            micloud_http::drive_resolve_download_spec(&cfg, &fid, prefer_post_fallback == JNI_TRUE)?
        };
        Ok(JniEnvelope::ok(spec, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDownloadFile(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    file_id: JString,
    dest_path: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let fid = get_string(env, file_id)?;
        let dest = get_string(env, dest_path)?;
        let (spec, ck) = if is_gallery_mode == JNI_TRUE {
            micloud_http::gallery_resolve_download_spec(&cfg, &fid)?
        } else {
            micloud_http::drive_resolve_download_spec(&cfg, &fid, false)?
        };
        let dl_res = micloud_http::download_spec_to_file(&spec, &dest)?;
        Ok(JniEnvelope::ok(dl_res, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDownloadThumbnailToFile(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    url: JString,
    dest_path: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let target_url = get_string(env, url)?;
        let dest = get_string(env, dest_path)?;
        let (dl_res, ck) = micloud_http::download_thumbnail_to_file(&cfg, &target_url, &dest)?;
        Ok(JniEnvelope::ok(dl_res, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDownloadBytes(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    file_id: JString,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        let res = (|| -> Result<Vec<u8>, MiCloudError> {
            let cfg = parse_session(&mut env, session_json)?;
            let fid = get_string(&mut env, file_id)?;
            let (spec, _ck) = if is_gallery_mode == JNI_TRUE {
                micloud_http::gallery_resolve_download_spec(&cfg, &fid)?
            } else {
                micloud_http::drive_resolve_download_spec(&cfg, &fid, false)?
            };
            micloud_http::download_spec_to_bytes(&spec)
        })();
        match res {
            Ok(bytes) => env
                .byte_array_from_slice(&bytes)
                .map(|a| a.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDownloadThumbnailUrl(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    url: JString,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        let res = (|| -> Result<Vec<u8>, MiCloudError> {
            let cfg = parse_session(&mut env, session_json)?;
            let target_url = get_string(&mut env, url)?;
            let (bytes, _ck) = micloud_http::download_thumbnail_url(&cfg, &target_url)?;
            Ok(bytes)
        })();
        match res {
            Ok(bytes) => env
                .byte_array_from_slice(&bytes)
                .map(|a| a.into_raw())
                .unwrap_or(std::ptr::null_mut()),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeUploadFile(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    parent_id: JString,
    file_name: JString,
    mime_type: JString,
    local_create_time_ms: jlong,
    local_modify_time_ms: jlong,
    source_path: JString,
    expected_size_bytes: jlong,
    expected_sha1: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let parent = get_string(env, parent_id)?;
        let fname = get_string(env, file_name)?;
        let mime = get_string(env, mime_type)?;
        let src = get_string(env, source_path)?;
        let expected_size = if expected_size_bytes > 0 {
            Some(expected_size_bytes as u64)
        } else {
            None
        };
        let expected_sha = get_optional_trimmed_string(env, expected_sha1)?;
        let (res, ck) = if is_gallery_mode == JNI_TRUE {
            micloud_http::gallery_upload_file(
                &cfg,
                &parent,
                &fname,
                &mime,
                local_create_time_ms,
                local_modify_time_ms,
                &src,
                expected_size,
                expected_sha.as_deref(),
            )?
        } else {
            micloud_http::drive_upload_file(
                &cfg,
                &parent,
                &fname,
                &mime,
                local_create_time_ms,
                local_modify_time_ms,
                &src,
                expected_size,
                expected_sha.as_deref(),
            )?
        };
        Ok(JniEnvelope::ok(res, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeUploadFd(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    parent_id: JString,
    file_name: JString,
    mime_type: JString,
    local_create_time_ms: jlong,
    local_modify_time_ms: jlong,
    raw_fd: jint,
    expected_size_bytes: jlong,
    expected_sha1: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let parent = get_string(env, parent_id)?;
        let fname = get_string(env, file_name)?;
        let mime = get_string(env, mime_type)?;
        let expected_size = if expected_size_bytes > 0 {
            Some(expected_size_bytes as u64)
        } else {
            None
        };
        let expected_sha = get_optional_trimmed_string(env, expected_sha1)?;
        let (res, ck) = if is_gallery_mode == JNI_TRUE {
            micloud_http::gallery_upload_raw_fd(
                &cfg,
                &parent,
                &fname,
                &mime,
                local_create_time_ms,
                local_modify_time_ms,
                raw_fd,
                expected_size,
                expected_sha.as_deref(),
            )?
        } else {
            micloud_http::drive_upload_raw_fd(
                &cfg,
                &parent,
                &fname,
                &mime,
                local_create_time_ms,
                local_modify_time_ms,
                raw_fd,
                expected_size,
                expected_sha.as_deref(),
            )?
        };
        Ok(JniEnvelope::ok(res, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDriveUploadBytes(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    parent_id: JString,
    file_name: JString,
    mime_type: JString,
    payload: JByteArray,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let parent = get_string(env, parent_id)?;
        let fname = get_string(env, file_name)?;
        let mime = get_string(env, mime_type)?;
        let bytes = env
            .convert_byte_array(&payload)
            .map_err(|e| MiCloudError::invalid_params(format!("JNI bytes error: {e}"), 10008))?;
        let (res, ck) = micloud_http::drive_upload_bytes(&cfg, &parent, &fname, &mime, &bytes)?;
        Ok(JniEnvelope::ok(res, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDriveRename(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    record_id: JString,
    new_name: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let rid = get_string(env, record_id)?;
        let nname = get_string(env, new_name)?;
        let ck = micloud_http::drive_rename(&cfg, &rid, &nname)?;
        Ok(JniEnvelope::ok(true, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeMoveToTrash(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    is_gallery_mode: jboolean,
    targets_json: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let raw_targets = get_string(env, targets_json)?;
        let targets: Vec<RustDeleteTarget> = serde_json::from_str(&raw_targets)
            .map_err(|e| MiCloudError::invalid_params(format!("解析删除目标失败: {e}"), 10008))?;
        let (res, ck) = if is_gallery_mode == JNI_TRUE {
            micloud_http::gallery_delete_items(&cfg, &targets)?
        } else {
            micloud_http::drive_move_to_trash(&cfg, &targets)?
        };
        Ok(JniEnvelope::ok(res, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDriveListTrash(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    cursor: JString,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let cur = if cursor.is_null() {
            None
        } else {
            let s = get_string(env, cursor)?;
            if s.is_empty() { None } else { Some(s) }
        };
        let (page, ck) = micloud_http::drive_list_trash(&cfg, cur.as_deref())?;
        Ok(JniEnvelope::ok(page, ck))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_midrive_gallery_rust_AetherNative_nativeDriveTrashAction(
    mut env: JNIEnv,
    _class: JClass,
    session_json: JString,
    trash_id: JString,
    is_purge: jboolean,
) -> jstring {
    jni_json_call(&mut env, |env| {
        let cfg = parse_session(env, session_json)?;
        let tid = get_string(env, trash_id)?;
        let ck = if is_purge == JNI_TRUE {
            micloud_http::drive_purge_trash(&cfg, &tid)?
        } else {
            micloud_http::drive_restore_trash(&cfg, &tid)?
        };
        Ok(JniEnvelope::ok(true, ck))
    })
}
