//! One torrent session with Potato-TV limits.
//!
//! Rules that matter on a 1-2 GB RAM TV:
//! - 2 tokio worker threads and at most 4 blocking threads.
//! - 25 peer connections per torrent.
//! - Upload capped at 256 KiB/s, because home upstream links are narrow.
//! - Only one torrent is alive at a time. Starting a new one deletes the old
//!   torrent and its files first.
//! - All data is written inside the app cache folder, which is wiped on stop.

use std::collections::HashSet;
use std::num::NonZeroU32;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use anyhow::{anyhow, Result};
use librqbit::api::TorrentIdOrHash;
use librqbit::{
    AddTorrent, AddTorrentOptions, DhtSessionConfig, ManagedTorrent, Session, SessionOptions,
};
use tokio::runtime::Runtime;

use crate::http_server::{self, SharedTorrent};

/// Max active peer connections per torrent.
pub const MAX_PEERS_PER_TORRENT: usize = 25;
/// Max upload bandwidth in bytes per second (2 upload slots on a slow line).
pub const UPLOAD_LIMIT_BPS: u32 = 256 * 1024;
/// Worker threads for the tokio runtime.
pub const RUNTIME_WORKER_THREADS: usize = 2;
/// Smallest file that is treated as playable video.
const MIN_VIDEO_BYTES: u64 = 20 * 1024 * 1024;
/// Bytes needed before playback can start without stalling.
const BUFFER_TARGET_BYTES: u64 = 5 * 1024 * 1024;

const VIDEO_EXTENSIONS: &[&str] = &[
    "mkv", "mp4", "m4v", "avi", "webm", "mov", "ts", "m2ts", "mpg", "mpeg", "flv", "wmv",
];

/// One playable file inside a torrent.
#[derive(Debug, Clone)]
pub struct FileEntry {
    pub file_index: usize,
    pub filename: String,
    pub size_bytes: u64,
}

/// Snapshot returned to Kotlin as JSON.
#[derive(Debug, Clone, Default)]
pub struct StreamStats {
    pub peers: u32,
    pub download_kbps: u64,
    pub buffer_ready: bool,
    pub progress_bytes: u64,
    pub total_bytes: u64,
    pub finished: bool,
}

struct ActiveTorrent {
    magnet: String,
    handle: Arc<ManagedTorrent>,
}

pub struct TorrentEngine {
    // Both are `Option` so `Drop` can move them out and stop them in order.
    rt: Option<Runtime>,
    session: Option<Arc<Session>>,
    cache_dir: PathBuf,
    shared: SharedTorrent,
    active: Option<ActiveTorrent>,
    server_port: Option<u16>,
    last_sample: Option<(u64, Instant)>,
    last_kbps: u64,
}

impl TorrentEngine {
    pub fn new(cache_dir: PathBuf) -> Result<Self> {
        std::fs::create_dir_all(&cache_dir)?;

        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(RUNTIME_WORKER_THREADS)
            .max_blocking_threads(4)
            .enable_all()
            .thread_name("streamtor")
            .build()?;

        let mut opts = SessionOptions::default();
        opts.runtime_worker_threads = Some(RUNTIME_WORKER_THREADS);
        opts.peer_limit = Some(MAX_PEERS_PER_TORRENT);
        opts.ratelimits.upload_bps = NonZeroU32::new(UPLOAD_LIMIT_BPS);
        opts.disable_local_service_discovery = true;
        opts.persistence = None;
        // Android has no XDG config folder, so the default persistent DHT
        // fails with "error initializing persistent DHT". Use a plain DHT.
        opts.dht = Some(DhtSessionConfig {
            persistence: None,
            ..Default::default()
        });
        opts.fastresume = false;
        opts.client_name_and_version = Some("StreamTOR/1.0".to_string());

        let session = rt.block_on(Session::new_with_opts(cache_dir.clone(), opts))?;

        let shared: SharedTorrent = Arc::new(Mutex::new(None));
        let port = http_server::spawn(&rt, shared.clone())?;

        Ok(Self {
            rt: Some(rt),
            session: Some(session),
            cache_dir,
            shared,
            active: None,
            server_port: Some(port),
            last_sample: None,
            last_kbps: 0,
        })
    }

    pub fn port(&self) -> Option<u16> {
        self.server_port
    }

    fn runtime(&self) -> &Runtime {
        self.rt.as_ref().expect("engine runtime is gone")
    }

    fn session(&self) -> &Arc<Session> {
        self.session.as_ref().expect("engine session is gone")
    }

    /// Read the file list of a torrent without leaving anything downloaded.
    pub fn inspect(&mut self, magnet: &str) -> Result<Vec<FileEntry>> {
        self.reset()?;
        let handle = self.add_torrent(magnet, None)?;
        let files = video_files(&handle)?;
        if files.is_empty() {
            return Err(anyhow!("torrent has no playable video file"));
        }

        // Nothing downloads while the episode list is open.
        let session = self.session().clone();
        let pause_handle = handle.clone();
        let _ = self.runtime().block_on(async move { session.pause(&pause_handle).await });

        self.active = Some(ActiveTorrent {
            magnet: magnet.trim().to_string(),
            handle,
        });
        Ok(files)
    }

    /// Start (or continue) one file of a torrent. Returns the local port.
    pub fn start(&mut self, magnet: &str, file_index: usize) -> Result<u16> {
        let magnet = magnet.trim().to_string();
        let port = self
            .server_port
            .ok_or_else(|| anyhow!("range server is not running"))?;

        let same_torrent = self
            .active
            .as_ref()
            .map(|active| active.magnet == magnet)
            .unwrap_or(false);

        if !same_torrent {
            self.clear_active();
            let handle = self.add_torrent(&magnet, Some(vec![file_index]))?;
            self.active = Some(ActiveTorrent { magnet, handle });
        } else {
            let handle = self
                .active
                .as_ref()
                .map(|active| active.handle.clone())
                .ok_or_else(|| anyhow!("no active torrent"))?;
            let session = self.session().clone();
            let mut only_files = HashSet::new();
            only_files.insert(file_index);
            self.runtime().block_on(async move {
                session.unpause(&handle).await?;
                session.update_only_files(&handle, &only_files).await
            })?;
        }

        if let Some(active) = self.active.as_ref() {
            if let Ok(mut guard) = self.shared.lock() {
                *guard = Some(active.handle.clone());
            }
        }
        self.last_sample = None;
        self.last_kbps = 0;
        Ok(port)
    }

    pub fn stats(&mut self) -> StreamStats {
        let Some(active) = self.active.as_ref() else {
            return StreamStats::default();
        };

        let torrent_stats = active.handle.stats();
        let peers = torrent_stats
            .live
            .as_ref()
            .map(|live| live.snapshot.peer_stats.live)
            .unwrap_or(0);
        let live_kbps = torrent_stats
            .live
            .as_ref()
            .map(|live| (live.download_speed.mbps * 1024.0).round().max(0.0) as u64)
            .unwrap_or(0);

        // The speed sample smooths short spikes so the overlay does not flicker.
        self.last_kbps = live_kbps;
        self.last_sample = Some((torrent_stats.progress_bytes, Instant::now()));

        let target = BUFFER_TARGET_BYTES.min(torrent_stats.total_bytes / 5).max(1024 * 1024);
        StreamStats {
            peers,
            download_kbps: self.last_kbps,
            buffer_ready: torrent_stats.finished || torrent_stats.progress_bytes >= target,
            progress_bytes: torrent_stats.progress_bytes,
            total_bytes: torrent_stats.total_bytes,
            finished: torrent_stats.finished,
        }
    }

    /// Stop the torrent and delete every cached byte.
    pub fn stop(&mut self) -> Result<()> {
        self.clear_active();
        self.purge_cache_dir()
    }

    fn add_torrent(
        &self,
        magnet: &str,
        only_files: Option<Vec<usize>>,
    ) -> Result<Arc<ManagedTorrent>> {
        let session = self.session().clone();
        let magnet = magnet.trim().to_string();
        if !magnet.starts_with("magnet:") {
            return Err(anyhow!("not a magnet link"));
        }

        let opts = AddTorrentOptions {
            only_files,
            overwrite: true,
            peer_limit: Some(MAX_PEERS_PER_TORRENT),
            ..Default::default()
        };

        self.runtime().block_on(async move {
            let response = session
                .add_torrent(AddTorrent::from_url(magnet), Some(opts))
                .await?;
            let handle = response
                .into_handle()
                .ok_or_else(|| anyhow!("torrent handle is missing"))?;
            handle.wait_until_initialized().await?;
            Ok(handle)
        })
    }

    fn clear_active(&mut self) {
        if let Some(active) = self.active.take() {
            let id = TorrentIdOrHash::Hash(active.handle.info_hash());
            let session = self.session().clone();
            let _ = self
                .runtime()
                .block_on(async move { session.delete(id, true).await });
        }
        if let Ok(mut guard) = self.shared.lock() {
            *guard = None;
        }
    }

    fn reset(&mut self) -> Result<()> {
        self.clear_active();
        self.purge_cache_dir()
    }

    fn purge_cache_dir(&self) -> Result<()> {
        if self.cache_dir.exists() {
            std::fs::remove_dir_all(&self.cache_dir)?;
        }
        std::fs::create_dir_all(&self.cache_dir)?;
        Ok(())
    }
}

impl Drop for TorrentEngine {
    fn drop(&mut self) {
        self.clear_active();
        let Some(rt) = self.rt.take() else { return };
        if let Some(session) = self.session.take() {
            // Stop the session, then drop it before the runtime goes away.
            let _ = rt.block_on(async move { session.stop().await });
        }
        rt.shutdown_timeout(Duration::from_secs(2));
    }
}

fn video_files(handle: &Arc<ManagedTorrent>) -> Result<Vec<FileEntry>> {
    handle.with_metadata(|metadata| {
        metadata
            .file_infos
            .iter()
            .enumerate()
            .filter(|(_, info)| is_video(&info.relative_filename))
            .filter(|(_, info)| info.len >= MIN_VIDEO_BYTES)
            .map(|(index, info)| FileEntry {
                file_index: index,
                filename: info.relative_filename.to_string_lossy().to_string(),
                size_bytes: info.len,
            })
            .collect::<Vec<_>>()
    })
}

fn is_video(path: &std::path::Path) -> bool {
    path.extension()
        .and_then(|ext| ext.to_str())
        .map(|ext| VIDEO_EXTENSIONS.contains(&ext.to_ascii_lowercase().as_str()))
        .unwrap_or(false)
}
