# StreamTOR — Project Specification

Working directory: `D:\StreamTOR`
Project type: Ultra-lightweight Rust + Kotlin Android TV torrent streamer
Status: specification only. No code yet.

---

## 1. Executive summary and core constraints

Build an open-source, **read-only** Android TV streaming app, plus a fully automated,
scheduled admin web crawler.

### Target hardware ("Potato" Android TVs)
- Must run smoothly, with no Out-Of-Memory (OOM) crashes, on low-end Android TV devices.
- 1 GB – 2 GB RAM.
- Quad-core ARM Cortex-A35 / A53 CPU.
- Slow eMMC flash storage.
- 2.4 GHz Wi-Fi.

### Other constraints
- **Minimum OS:** Android 8.0 Oreo (API level 26).
- **Developer environment:** the developer has a low-spec PC and zero server budget.
  All Rust cross-compilation, Android APK builds, and scheduled admin crawling run
  automatically on GitHub Actions in the cloud. **Zero local compilation.**
- **Zero manual link pasting:** the admin enters top-level listing / category seed URLs
  once, in `seed_urls.txt`, plus optional apibay search terms in `apibay_queries.txt`.
  A scheduled GitHub Action crawls for newly posted pages and for apibay.org search
  results, extracts IMDb IDs and magnet links, removes duplicates, and updates
  `catalog.json`.
- **Access model:** view-only client app. End users cannot paste magnet links or search
  external trackers. Only content found by the admin crawler appears in the app.
- **Zero-cost infrastructure:** $0 hosting, using GitHub (repo + Actions + raw/Pages
  JSON delivery) and Cinemeta (`v3-cinemeta.strem.io`) for free, keyless,
  IMDb-indexed metadata and artwork.

---

## 2. Monorepo directory structure

```
/
├── .github/
│   └── workflows/
│       ├── update-catalog.yml      # cron every 6h + manual trigger -> crawler.py -> commit catalog.json
│       └── build-android-apk.yml   # cross-compile Rust .so libs (cargo-ndk) + build Android TV APK in the cloud
├── admin-scraper/
│   ├── seed_urls.txt               # one-time setup: top-level listing/category URLs (no login required)
│   ├── config.json                 # max_pages_per_seed, request_delay_sec, post_url_regex
│   ├── apibay_queries.txt          # extra apibay.org search terms, one per line
│   ├── crawler.py                  # incremental crawler: new pages -> IMDb IDs + magnets,
│   │                               # and apibay.org q.php results -> magnets + IMDb IDs
│   ├── imdb_cache.json             # cache: torrent title -> IMDb ID (Cinemeta lookup)
│   ├── seen_urls.json              # state cache of already-crawled post URLs
│   ├── unmatched.log               # auto-generated log of pages without IMDb ID or magnet
│   ├── requirements.txt            # requests, beautifulsoup4
│   └── catalog.json                # auto-generated catalog consumed by the app
├── rust-engine/
│   ├── Cargo.toml                  # librqbit, tokio, axum/tiny_http, jni
│   └── src/
│       ├── lib.rs                  # JNI exports: initEngine, inspectTorrentFiles, startStream, getStreamStats, stopStream
│       ├── torrent_manager.rs      # librqbit session with strict Potato-TV RAM/peer/storage limits
│       └── http_server.rs          # localhost HTTP Range server (127.0.0.1), sequential pieces
└── android-tv-app/
    ├── build.gradle.kts
    ├── settings.gradle.kts
    └── app/
        ├── build.gradle.kts        # Media3 (ExoPlayer), Coil, Retrofit/OkHttp, Compose TV / Leanback
        └── src/main/
            ├── AndroidManifest.xml # Leanback launcher intent, FOREGROUND_SERVICE, INTERNET
            ├── jniLibs/            # target dir for arm64-v8a and armeabi-v7a Rust .so binaries
            ├── java/com/app/streamer/
            │   ├── MainActivity.kt
            │   ├── data/
            │   │   ├── CatalogRepository.kt   # catalog.json + Cinemeta metadata
            │   │   └── Models.kt              # CatalogItem, StreamSource, CinemetaMeta, EpisodeInfo
            │   ├── engine/
            │   │   ├── RustBridge.kt          # JNI bindings to librust_engine.so
            │   │   └── StreamService.kt       # foreground service, engine lifecycle + cleanup
            │   └── ui/
            │       ├── HomeScreen.kt          # D-pad focusable Movie and Series rows
            │       ├── DetailsScreen.kt       # season tabs, episode list, quality/source selector
            │       └── PlayerActivity.kt      # Media3 ExoPlayer with audio/subtitle track switcher
            └── res/
```

---

## 3. Component 1 — automated admin crawler (`/admin-scraper`)

### Hands-free workflow
1. **One-time seed setup (`seed_urls.txt`):** the admin enters only the main listing /
   category URLs once (e.g. `https://example.com/movies`, `https://example.com/series`).
2. **Scheduled auto-crawl:** `.github/workflows/update-catalog.yml` runs every 6 hours
   via cron, and also supports manual `workflow_dispatch` runs.
3. **Incremental discovery (`crawler.py`):**
   - Reads `seed_urls.txt` and `config.json` (`max_pages_per_seed`, default 3).
   - Fetches each listing page. Detects and follows standard pagination links
     (`/page/2/`, `?page=2`, `rel="next"`) up to `max_pages_per_seed`.
   - Collects all internal post/item links on those listing pages. Filters out
     navigation, tag, login, and static asset links.
   - Checks `seen_urls.json`. Any URL already there is skipped immediately, so runs
     finish in seconds.
   - Fetches each newly discovered post page, with polite delay `request_delay_sec`
     and a 15 s timeout.
4. **Extraction and classification rules:**
   - **IMDb ID:** scan post HTML and links for `tt\d{7,8}` (e.g. inside `imdb.com`
     anchors or body text).
   - **Magnet:** extract all unique `magnet:\?xt=urn:btih:[a-zA-Z0-9]+[^"'\s<>]*`
     links on the post. Unescape `&amp;` to `&`.
   - **Display name (`dn=`) parsing:**
     - Extract quality tag: `2160p`, `1080p`, `720p`, `480p`, or `Default`.
     - Detect Series vs. Movie: check `dn=` and the page title for `S\d{1,2}` or
       `Season\s*\d+`.
     - If series: extract season integer (`S01` -> 1) and optional episode integer
       (`S01E03` -> 3). If no episode tag is present, set `"is_season_pack": true`.
   - **Merge and deduplicate:** group streams under their matching `imdb_id` in
     `catalog.json`. Append new seasons / episodes / qualities without duplicating
     existing infohashes. Record processed post URLs in `seen_urls.json`. Log failed
     pages to `unmatched.log`.

### Second source: apibay.org search API

`crawler.py` also reads torrents directly from the apibay.org search API. One request
per search term and category:

```
https://apibay.org/q.php?q=<QUERY>&cat=<CATEGORY_ID>
```

Category IDs used: **201** Movies, **202** Movies DVDR, **205** TV Shows,
**207** HD Movies, **208** HD TV Shows. 205 and 208 produce `type: "series"`, the
other three produce `type: "movie"`. The category list is in `config.json`.

- **Search terms** come from `apibay.queries` in `config.json` (default `1080p`,
  `2160p`, `720p`) plus one term per line in `apibay_queries.txt`. An IMDb ID works as
  a term (`q=tt1375666`), and apibay then returns that title's torrents.
- **Fields used:** `name` (quality, season, episode), `info_hash` (magnet), `imdb`
  (catalog key), `category` (type), `seeders` (dead-torrent filter).
- **Magnet:** built from `info_hash` plus `dn=<name>` and four public trackers.
- **Skip rules:** the `No results returned` placeholder, missing or invalid infohash,
  items with fewer seeders than `apibay.min_seeders`, and items with no IMDb ID. Items
  with no IMDb ID are written to `unmatched.log`.
- **Missing IMDb IDs are resolved through Cinemeta.** apibay TV items often carry an
  empty `imdb` field. The crawler cleans the torrent name (`Breaking.Bad.S01E02.1080p`
  -> `Breaking Bad`), searches
  `https://v3-cinemeta.strem.io/catalog/{type}/top/search={query}.json`, and accepts
  only an exact title match (case and punctuation ignored). A near-miss title is
  rejected, so a wrong film never enters the catalog. Positive matches are cached in
  `imdb_cache.json`; failed lookups are not cached, so they are retried next run.
  Switch it off with `apibay.resolve_missing_imdb: false`.
- **Rate limit:** `apibay.request_delay_sec` (default 1.5 s) between requests. An HTTP
  429 is retried once after `apibay.retry_delay_sec` (default 10 s).
- **Volume guard:** `apibay.max_new_items_per_run` (default 300) and
  `apibay.max_results_per_query` (default 100).
- **No seen-list:** apibay results are re-read every run. The infohash merge ignores
  torrents that are already in the catalog, so only new torrents change the file.

### `catalog.json` schema

```json
{
  "version": 1,
  "updated_at": "2026-12-24T12:00:00Z",
  "items": [
    {
      "imdb_id": "tt1254207",
      "type": "movie",
      "streams": [
        { "label": "1080p", "magnet": "magnet:?xt=urn:btih:..." },
        { "label": "720p", "magnet": "magnet:?xt=urn:btih:..." }
      ]
    },
    {
      "imdb_id": "tt0903747",
      "type": "series",
      "streams": [
        {
          "label": "Season 1 (1080p)",
          "season": 1,
          "episode": null,
          "is_season_pack": true,
          "magnet": "magnet:?xt=urn:btih:..."
        },
        {
          "label": "S02E01 (1080p)",
          "season": 2,
          "episode": 1,
          "is_season_pack": false,
          "magnet": "magnet:?xt=urn:btih:..."
        }
      ]
    }
  ]
}
```

---

## 4. Component 2 — Rust torrent engine (`/rust-engine`)

### Core crates
- **librqbit** — pure Rust BitTorrent engine. Avoids C++ OpenSSL/Boost Android NDK
  cross-compile problems.
- **tokio** — multi-threaded runtime, limited to **2 worker threads** to save CPU and
  RAM on quad-core TVs.
- **jni** — Android JNI bindings.

### Mandatory "Potato-TV" resource limits
1. **Single active torrent policy.** Only one torrent session at a time. A
   `startStream` call must immediately cancel, drop, and delete files of the previous
   torrent before starting the new one.
2. **Peer and connection caps.**
   - Max active peer connections per torrent: **25**. This stops cheap 2.4 GHz Wi-Fi
     chips from dropping packets or overheating.
   - Max upload slots: **2**. This stops upload saturation on asymmetrical home
     connections.
3. **Storage and buffer management.**
   - Write temporary data only inside the Android app cache directory:
     `context.cacheDir/torrent_cache`.
   - Use sequential piece prioritisation, with high priority on the first **2 %** and
     last **1 %** of the target video file, so MKV/MP4 headers load in 3–5 s.
   - Serve a local HTTP endpoint on `127.0.0.1:<ephemeral_port>/stream/<file_index>`
     that supports HTTP **206 Partial Content** (Range headers) for seeking.
4. **Auto-purge on stop.** `stopStream()` must shut down the torrent handle and
   recursively delete `context.cacheDir/torrent_cache`, so the small 8 GB eMMC storage
   never fills up.

### Season pack episode resolution
- When `is_season_pack == true`, the Kotlin app calls `inspectTorrentFiles(magnet)`
  first.
- Rust fetches only the torrent metadata (`ut_metadata`, under 2 MB RAM) and returns a
  JSON array:
  `[{ "file_index": 0, "filename": "...", "size_bytes": 12345 }]`
- Kotlin matches the selected episode (`S01E02` / `1x02` / `E02` regex) to its
  `file_index`, then calls `startStream(magnet, fileIndex)`.

### JNI interface (`RustBridge.kt` <-> `lib.rs`)
```
external fun initEngine(cacheDirPath: String)
external fun inspectTorrentFiles(magnet: String): String   // JSON list of video files
external fun startStream(magnet: String, fileIndex: Int): String  // returns http://127.0.0.1:<port>/stream/<fileIndex>
external fun getStreamStats(): String                      // {"peers":12,"download_kbps":2400,"buffer_ready":true}
external fun stopStream()
```

---

## 5. Component 3 — Kotlin Android TV app (`/android-tv-app`)

### Metadata and poster strategy (zero API keys, low RAM)
- **Cinemeta integration:** for each `imdb_id` in `catalog.json`, fetch metadata from
  Cinemeta (movies and series). *(See open point 1: the URL in the brief is incomplete.)*
- **Local disk cache:** cache `catalog.json` and Cinemeta JSON for 24 hours
  (OkHttp cache, max 10 MB), so app start is instant.
- **Image memory cap:** Coil with a strict **16 MB** memory cache ceiling,
  **RGB_565** bitmap config (50 % less RAM than ARGB_8888), and downsampled
  **240x360 px** posters. This prevents OOM crashes while scrolling.

### UI and D-pad navigation
- **Framework:** Jetpack Compose for TV (`androidx.tv:tv-material`) or Leanback XML.
  Dark theme **#0F0F0F** only. No heavy blur or shadow shaders.
- **100 % D-pad compatible:** every card, season tab, episode row and player control
  needs a clear focus state (scale or border highlight), reachable with the TV remote
  only: `DPAD_UP`, `DPAD_DOWN`, `DPAD_LEFT`, `DPAD_RIGHT`, `DPAD_CENTER`, `BACK`.
- **Home screen:** horizontal rows, split into Movies and TV Shows.
- **Details screen:**
  - Shows poster, title, year, IMDb rating and synopsis.
  - **Movies:** quality selector buttons (e.g. "Play 1080p", "Play 720p").
  - **Series:** horizontal season tabs (Season 1, Season 2) plus a vertical episode
    list filled from the Cinemeta `videos` array. Selecting an episode resolves the
    matching magnet and `file_index`, then starts playback.

### Playback and track switching (`PlayerActivity.kt`)
- **Player:** `androidx.media3:media3-exoplayer`, with hardware MediaCodec priority
  (`DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF`) and a `DefaultLoadControl`
  tuned for low-RAM TVs: minimum buffer 15 s, maximum buffer 30 s, buffer for
  playback 3 s.
- **Pre-buffer overlay:** before playback starts, show a light loading indicator with
  the live peer count and download speed from `getStreamStats()`, until about 5 MB
  are buffered.
- **Multi-audio and embedded subtitles:** an on-screen OSD button (open with
  `DPAD_DOWN` / `DPAD_CENTER` during playback) opens audio-track and subtitle-track
  pickers. Use Media3's `TrackSelectionOverride` API, so users can switch embedded MKV
  audio languages and internal SRT / ASS / PGS subtitles.
- **Lifecycle safety:** run the Rust engine in a bound Android foreground service
  (`StreamService`). Pressing `BACK` to leave `PlayerActivity` must call `stopStream()`
  at once and clear the cache.

---

## 6. CI/CD workflows (`.github/workflows/`)

### 1. `update-catalog.yml`
- **Triggers:**
  - `schedule: cron '0 */6 * * *'` — automatic crawl every 6 hours.
  - `push` — when `admin-scraper/seed_urls.txt` or `admin-scraper/config.json` change.
  - `workflow_dispatch` — one-click manual run from the Actions tab.
- **Permissions:** `contents: write`.
- **Steps:**
  1. Checkout repository.
  2. Set up Python 3.11 and install `admin-scraper/requirements.txt`.
  3. Run `python admin-scraper/crawler.py`.
  4. Commit and push the updated `admin-scraper/catalog.json`,
     `admin-scraper/seen_urls.json` and `admin-scraper/unmatched.log`, if anything
     changed.

### 2. `build-android-apk.yml`
- **Triggers:** `push` to `main` when `rust-engine/**` or `android-tv-app/**` change,
  plus `workflow_dispatch`.
- **Steps:**
  1. Install Rust toolchain and targets `aarch64-linux-android` and
     `armv7-linux-androideabi`.
  2. Install Android NDK and `cargo-ndk`.
  3. Compile `rust-engine` into
     `android-tv-app/app/src/main/jniLibs/arm64-v8a/librust_engine.so` and
     `armeabi-v7a/librust_engine.so`, with `--release`, `strip = true` and `lto = true`
     for the smallest possible binary.
  4. Run `./gradlew assembleDebug` (and optionally a signed release build if keystore
     secrets are present).
  5. Upload the `.apk` as a downloadable GitHub Actions artifact.

---

## 7. Implementation order (for the coding agent)

Execute and verify in this exact order:
1. **Scaffold monorepo + admin-scraper:** `crawler.py`, `seed_urls.txt`, `config.json`,
   empty `seen_urls.json`, schema validation, and `.github/workflows/update-catalog.yml`.
2. **Build rust-engine:** librqbit manager with 25-peer cap, sequential piece priority,
   HTTP Range server, JNI bindings. Verify compilation for `aarch64-linux-android` and
   `armv7-linux-androideabi`.
3. **Build android-tv-app:** `CatalogRepository` (GitHub JSON + Cinemeta), Coil RGB_565
   image loader, D-pad Home and Details screens, `StreamService`, and `PlayerActivity`
   (Media3 ExoPlayer with embedded audio/subtitle track selector).
4. **Configure `build-android-apk.yml`:** verify that end-to-end cloud compilation
   produces an installable Android TV APK (`minSdk = 26`).

---

## 8. Working rules for this project

- All files live under `D:\StreamTOR`. Do not install anything.
- Do not write temporary files to `C:`. Git Bash uses `/tmp` (on `C:`), so set
  `TMPDIR=/d/StreamTOR/.tmp`, `npm_config_cache` and `PIP_CACHE_DIR` to `D:` for each
  command.
- Builds and crawls run in GitHub Actions, not on this PC.

---

## 9. Confirmed decisions (answers to the open points)

**Status: confirmed by the project owner on 2026-12-24.**

1. **Cinemeta URLs.** Confirmed with one correction. The owner wrote the series URL as
   `https://strem.io{imdb_id}.json`; I tested that host and it only returns HTTP 301, it
   is not a metadata endpoint. The series endpoint on the same v3 host the owner
   approved returns HTTP 200 with real data. Final URLs for `CatalogRepository.kt`:
   - Movies: `https://v3-cinemeta.strem.io/meta/movie/{imdb_id}.json`
   - Series: `https://v3-cinemeta.strem.io/meta/series/{imdb_id}.json`
2. **catalog.json delivery.** GitHub Raw URL, held in the configurable constant
   `CATALOG_URL` in `CatalogRepository.kt`. The owner wrote the host as
   `https://githubusercontent.com...`; the working raw host is
   `https://raw.githubusercontent.com/<OWNER>/<REPO>/main/admin-scraper/catalog.json`
   (tested, HTTP 200). Use that form. Raw caches for about 5 minutes; the crawler runs
   every 6 hours, so this is acceptable.
3. **`post_url_regex` default** in `config.json`. Exactly as given:
   `^https?://[^/]+/(?!page/|category/|tag/|author/|wp-content/|wp-admin/|login|search|feed)[a-zA-Z0-9._-]+/?$`
   **Plus** same-domain (netloc) matching against the seed URL.
4. **apibay.org as a second source (owner request, 2026-12-24).** The crawler fetches
   torrents and IMDb IDs from `https://apibay.org/q.php?q=<QUERY>&cat=<CATEGORY_ID>`
   for categories 201, 202, 205, 207 and 208. Tested live: the response is a JSON
   array, and each item carries `name`, `info_hash`, `imdb`, `category` and `seeders`.
   Items from category 205/208 are stored as `series`, all others as `movie`. TV items
   often come back with an empty `imdb` field; the crawler then looks the title up on
   Cinemeta and accepts only an exact normalized title match. Matches are cached in
   `imdb_cache.json`. Titles that cannot be resolved are logged to `unmatched.log` and
   skipped, because `catalog.json` is keyed by IMDb ID. To target one show, use its
   IMDb ID as a search term in `apibay_queries.txt`.
5. **Torrent engine legal note.** The app is read-only, but the admin still decides the
   seed sites. Keep the repo README free of specific tracker names.
