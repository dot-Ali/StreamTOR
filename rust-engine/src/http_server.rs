//! Local HTTP Range server on 127.0.0.1.
//!
//! ExoPlayer asks for `GET /stream/<file_index>` and adds a `Range` header
//! when it seeks. Every request answers with 206 Partial Content if a Range
//! header is present, so seeking works on MKV and MP4 files alike.

use std::io::SeekFrom;
use std::sync::{Arc, Mutex};

use anyhow::{anyhow, Result};
use librqbit::ManagedTorrent;
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::runtime::Runtime;

/// The torrent that the server may read from. None means nothing is playing.
pub type SharedTorrent = Arc<Mutex<Option<Arc<ManagedTorrent>>>>;

const READ_CHUNK: usize = 256 * 1024;
const MAX_REQUEST_BYTES: usize = 8192;

/// Start the server on a free port and return that port.
pub fn spawn(rt: &Runtime, shared: SharedTorrent) -> Result<u16> {
    let (tx, rx) = std::sync::mpsc::channel();

    rt.spawn(async move {
        match TcpListener::bind(("127.0.0.1", 0)).await {
            Ok(listener) => {
                let port = listener
                    .local_addr()
                    .map(|addr| addr.port())
                    .unwrap_or_default();
                let _ = tx.send(Ok(port));
                loop {
                    match listener.accept().await {
                        Ok((socket, _)) => {
                            let state = shared.clone();
                            tokio::spawn(async move {
                                let _ = serve(socket, state).await;
                            });
                        }
                        Err(_) => break,
                    }
                }
            }
            Err(err) => {
                let _ = tx.send(Err(anyhow!("cannot bind 127.0.0.1: {err}")));
            }
        }
    });

    rx.recv()
        .unwrap_or_else(|_| Err(anyhow!("range server did not start")))
}

async fn serve(mut socket: TcpStream, shared: SharedTorrent) -> Result<()> {
    let request = read_request(&mut socket).await?;
    let Some(request) = request else {
        return Ok(());
    };

    let request_line = request.lines().next().unwrap_or_default();
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("GET");
    let path = parts.next().unwrap_or("/");

    let file_index = path
        .split('?')
        .next()
        .unwrap_or("")
        .trim_start_matches('/')
        .strip_prefix("stream/")
        .and_then(|value| value.parse::<usize>().ok());

    let Some(file_index) = file_index else {
        return write_plain(&mut socket, 404, "Not Found", "stream not found").await;
    };

    let handle = {
        let guard = shared.lock().map_err(|_| anyhow!("lock poisoned"))?;
        guard.clone()
    };
    let Some(handle) = handle else {
        return write_plain(&mut socket, 503, "Service Unavailable", "no active torrent").await;
    };

    let file_info = handle
        .with_metadata(|metadata| {
            metadata
                .file_infos
                .get(file_index)
                .map(|info| (info.len, info.relative_filename.to_string_lossy().to_string()))
        })
        .ok()
        .flatten();
    let Some((file_len, filename)) = file_info else {
        return write_plain(&mut socket, 404, "Not Found", "file index not found").await;
    };
    if file_len == 0 {
        return write_plain(&mut socket, 404, "Not Found", "empty file").await;
    }

    let range_header = request.lines().find_map(|line| {
        let lower = line.to_ascii_lowercase();
        lower
            .strip_prefix("range:")
            .map(|value| value.trim().to_string())
    });
    let Some((start, end)) = parse_range(range_header.as_deref(), file_len) else {
        return write_plain(&mut socket, 416, "Range Not Satisfiable", "bad range").await;
    };

    let mut stream = handle.stream(file_index).await?;
    if start > 0 {
        stream.seek(SeekFrom::Start(start)).await?;
    }

    let mut remaining = end - start + 1;
    let partial = range_header.is_some();
    let mut head = format!(
        "HTTP/1.1 {status} {reason}\r\n\
         Content-Type: {mime}\r\n\
         Content-Length: {len}\r\n\
         Accept-Ranges: bytes\r\n\
         Connection: close\r\n",
        status = if partial { 206 } else { 200 },
        reason = if partial { "Partial Content" } else { "OK" },
        mime = mime_of(&filename),
        len = remaining,
    );
    if partial {
        head.push_str(&format!(
            "Content-Range: bytes {start}-{end}/{file_len}\r\n"
        ));
    }
    head.push_str("\r\n");
    socket.write_all(head.as_bytes()).await?;

    if method.eq_ignore_ascii_case("HEAD") {
        let _ = socket.flush().await;
        return Ok(());
    }

    let mut chunk = vec![0u8; READ_CHUNK];
    while remaining > 0 {
        let want = std::cmp::min(remaining as usize, READ_CHUNK);
        let read = stream.read(&mut chunk[..want]).await?;
        if read == 0 {
            break;
        }
        if socket.write_all(&chunk[..read]).await.is_err() {
            // The player closed the connection, for example after a seek.
            return Ok(());
        }
        remaining -= read as u64;
    }
    let _ = socket.flush().await;
    Ok(())
}

async fn read_request(socket: &mut TcpStream) -> Result<Option<String>> {
    let mut request = Vec::with_capacity(512);
    let mut buffer = [0u8; 512];
    loop {
        let read = socket.read(&mut buffer).await?;
        if read == 0 {
            return Ok(None);
        }
        request.extend_from_slice(&buffer[..read]);
        if request.windows(4).any(|window| window == b"\r\n\r\n") {
            break;
        }
        if request.len() > MAX_REQUEST_BYTES {
            break;
        }
    }
    Ok(Some(String::from_utf8_lossy(&request).to_string()))
}

/// `Range: bytes=0-` -> (0, len - 1). None means an invalid range.
fn parse_range(header: Option<&str>, file_len: u64) -> Option<(u64, u64)> {
    let Some(header) = header else {
        return Some((0, file_len - 1));
    };
    let spec = header.strip_prefix("bytes=")?;
    let first = spec.split(',').next()?.trim();
    let (start_text, end_text) = first.split_once('-')?;

    if start_text.is_empty() {
        // Suffix range: last N bytes.
        let suffix: u64 = end_text.trim().parse().ok()?;
        if suffix == 0 {
            return None;
        }
        let start = file_len.saturating_sub(suffix);
        return Some((start, file_len - 1));
    }

    let start: u64 = start_text.trim().parse().ok()?;
    if start >= file_len {
        return None;
    }
    let end = if end_text.trim().is_empty() {
        file_len - 1
    } else {
        end_text.trim().parse::<u64>().ok()?.min(file_len - 1)
    };
    if end < start {
        return None;
    }
    Some((start, end))
}

async fn write_plain(
    socket: &mut TcpStream,
    status: u16,
    reason: &str,
    body: &str,
) -> Result<()> {
    let response = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: text/plain\r\nContent-Length: {len}\r\nConnection: close\r\n\r\n{body}",
        len = body.len(),
    );
    let _ = socket.write_all(response.as_bytes()).await;
    let _ = socket.flush().await;
    Ok(())
}

fn mime_of(filename: &str) -> &'static str {
    let lower = filename.to_ascii_lowercase();
    if lower.ends_with(".mp4") || lower.ends_with(".m4v") {
        "video/mp4"
    } else if lower.ends_with(".webm") {
        "video/webm"
    } else if lower.ends_with(".mkv") {
        "video/x-matroska"
    } else if lower.ends_with(".avi") {
        "video/x-msvideo"
    } else if lower.ends_with(".ts") || lower.ends_with(".m2ts") {
        "video/mp2t"
    } else {
        "application/octet-stream"
    }
}
