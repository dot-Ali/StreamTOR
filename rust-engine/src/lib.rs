//! JNI entry points called by `RustBridge.kt`.
//!
//! Every function returns a Java string:
//! - `initEngine`, `startStream`, `stopStream` return `""` on success, or a
//!   plain error message.
//! - `inspectTorrentFiles` returns a JSON array, or `{"error":"..."}`.
//! - `getStreamStats` returns a JSON object.
//!
//! Java class: `com.app.streamer.engine.RustBridge`.

pub mod http_server;
pub mod torrent_manager;

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::Mutex;

use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use once_cell::sync::OnceCell;
use serde_json::json;

use torrent_manager::TorrentEngine;

static ENGINE: OnceCell<Mutex<TorrentEngine>> = OnceCell::new();

fn engine() -> Option<&'static Mutex<TorrentEngine>> {
    ENGINE.get()
}

fn to_java(env: &mut JNIEnv, value: &str) -> jstring {
    match env.new_string(value) {
        Ok(string) => string.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn error_json(message: &str) -> String {
    json!({ "error": message }).to_string()
}

fn run<F>(env: &mut JNIEnv, work: F) -> jstring
where
    F: FnOnce() -> String,
{
    let result = catch_unwind(AssertUnwindSafe(work))
        .unwrap_or_else(|_| "engine panicked".to_string());
    to_java(env, &result)
}

/// `initEngine(cacheDirPath)`.
#[no_mangle]
pub extern "system" fn Java_com_app_streamer_engine_RustBridge_initEngine(
    mut env: JNIEnv,
    _class: JClass,
    cache_dir: JString,
) -> jstring {
    let path: String = match env.get_string(&cache_dir) {
        Ok(value) => value.into(),
        Err(_) => String::new(),
    };
    run(&mut env, move || {
        if ENGINE.get().is_some() {
            return String::new();
        }
        if path.trim().is_empty() {
            return "cache directory is empty".to_string();
        }
        match TorrentEngine::new(PathBuf::from(path)) {
            Ok(engine) => {
                let _ = ENGINE.set(Mutex::new(engine));
                String::new()
            }
            Err(err) => format!("{err}"),
        }
    })
}

/// `inspectTorrentFiles(magnet)` -> JSON array of video files.
#[no_mangle]
pub extern "system" fn Java_com_app_streamer_engine_RustBridge_inspectTorrentFiles(
    mut env: JNIEnv,
    _class: JClass,
    magnet: JString,
) -> jstring {
    let magnet: String = match env.get_string(&magnet) {
        Ok(value) => value.into(),
        Err(_) => String::new(),
    };
    run(&mut env, move || {
        let Some(engine) = engine() else {
            return error_json("engine is not initialized");
        };
        let Ok(mut guard) = engine.lock() else {
            return error_json("engine lock failed");
        };
        match guard.inspect(&magnet) {
            Ok(files) => {
                let list: Vec<_> = files
                    .iter()
                    .map(|file| {
                        json!({
                            "file_index": file.file_index,
                            "filename": file.filename,
                            "size_bytes": file.size_bytes,
                        })
                    })
                    .collect();
                json!(list).to_string()
            }
            Err(err) => error_json(&format!("{err}")),
        }
    })
}

/// `startStream(magnet, fileIndex)` -> `http://127.0.0.1:<port>/stream/<index>`.
#[no_mangle]
pub extern "system" fn Java_com_app_streamer_engine_RustBridge_startStream(
    mut env: JNIEnv,
    _class: JClass,
    magnet: JString,
    file_index: jni::sys::jint,
) -> jstring {
    let magnet: String = match env.get_string(&magnet) {
        Ok(value) => value.into(),
        Err(_) => String::new(),
    };
    let file_index = file_index.max(0) as usize;
    run(&mut env, move || {
        let Some(engine) = engine() else {
            return "engine is not initialized".to_string();
        };
        let Ok(mut guard) = engine.lock() else {
            return "engine lock failed".to_string();
        };
        match guard.start(&magnet, file_index) {
            Ok(port) => format!("http://127.0.0.1:{port}/stream/{file_index}"),
            Err(err) => format!("{err}"),
        }
    })
}

/// `getStreamStats()` -> `{"peers":12,"download_kbps":2400,"buffer_ready":true,...}`.
#[no_mangle]
pub extern "system" fn Java_com_app_streamer_engine_RustBridge_getStreamStats(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    run(&mut env, || {
        let Some(engine) = engine() else {
            return json!({
                "peers": 0,
                "download_kbps": 0,
                "buffer_ready": false,
                "error": "engine is not initialized",
            })
            .to_string();
        };
        let Ok(mut guard) = engine.lock() else {
            return error_json("engine lock failed");
        };
        let stats = guard.stats();
        json!({
            "peers": stats.peers,
            "download_kbps": stats.download_kbps,
            "buffer_ready": stats.buffer_ready,
            "progress_bytes": stats.progress_bytes,
            "total_bytes": stats.total_bytes,
            "finished": stats.finished,
        })
        .to_string()
    })
}

/// `stopStream()`.
#[no_mangle]
pub extern "system" fn Java_com_app_streamer_engine_RustBridge_stopStream(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    run(&mut env, || {
        let Some(engine) = engine() else {
            return String::new();
        };
        let Ok(mut guard) = engine.lock() else {
            return "engine lock failed".to_string();
        };
        match guard.stop() {
            Ok(()) => String::new(),
            Err(err) => format!("{err}"),
        }
    })
}
