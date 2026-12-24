# StreamTOR

A small Android TV app that streams torrents found by an automatic crawler.
Built for cheap TVs: 1–2 GB RAM, Cortex-A35/A53, Android 8.0 (API 26) or newer.

- **No local build.** Rust and APK builds run in GitHub Actions.
- **No user magnet links.** The app only shows titles from the admin catalog.
- **$0 hosting.** GitHub Raw serves `catalog.json`; Cinemeta serves posters and metadata.

## Layout

```
.github/workflows/
  update-catalog.yml     every 6 h: crawl -> commit catalog.json
  build-android-apk.yml  build the .so files and the APK -> downloadable artifact
admin-scraper/           crawler, seed URLs, apibay queries, catalog.json
rust-engine/             librqbit session + local HTTP Range server (JNI)
android-tv-app/          Jetpack Compose TV app (Home, Details, Player)
```

## One-time setup

1. Push this folder to a GitHub repository on branch `main`.
2. `CATALOG_URL` in
   `android-tv-app/app/src/main/java/com/app/streamer/data/CatalogRepository.kt`
   already points at `https://raw.githubusercontent.com/dot-Ali/StreamTOR/main/admin-scraper/catalog.json`.
   Change `dot-Ali/StreamTOR` only if you fork the project.
3. Add seed site URLs to `admin-scraper/seed_urls.txt` and search terms to
   `admin-scraper/apibay_queries.txt`, then commit. The catalog workflow starts on push.
4. Run **Actions → build-android-apk → Run workflow**, then download the
   `streamtor-debug-apk` artifact and install it on the TV with `adb install`.

## Limits

- One torrent at a time; 25 peers; 2 worker threads; 256 KiB/s upload cap.
- The engine writes to the app cache and deletes it when playback stops.
- Season packs download only the selected episode file.
