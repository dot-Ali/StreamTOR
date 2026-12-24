#!/usr/bin/env python3
"""StreamTOR admin crawler.

Two sources are merged into catalog.json:

1. Admin seed sites: post pages found on the seed listing pages. IMDb IDs and
   magnet links are extracted from the page HTML.
2. apibay.org search API: torrent names, infohashes and IMDb IDs are read from
   `https://apibay.org/q.php?q=<QUERY>&cat=<CATEGORY_ID>`.

Run with no arguments:

    python admin-scraper/crawler.py

All settings live in config.json. Seed sites live in seed_urls.txt. Extra apibay
search terms live in apibay_queries.txt.
"""

from __future__ import annotations

import datetime as dt
import json
import re
import sys
import time
import urllib.parse
from pathlib import Path

import requests
from bs4 import BeautifulSoup

BASE_DIR = Path(__file__).resolve().parent
SEED_FILE = BASE_DIR / "seed_urls.txt"
CONFIG_FILE = BASE_DIR / "config.json"
SEEN_FILE = BASE_DIR / "seen_urls.json"
CATALOG_FILE = BASE_DIR / "catalog.json"
UNMATCHED_LOG = BASE_DIR / "unmatched.log"
APIB_QUERIES_FILE = BASE_DIR / "apibay_queries.txt"
IMDB_CACHE_FILE = BASE_DIR / "imdb_cache.json"

# --- Patterns -------------------------------------------------------------

IMDB_RE = re.compile(r"tt\d{7,8}")
MAGNET_RE = re.compile(r"magnet:\?xt=urn:btih:[a-zA-Z0-9]+[^\"'<>\s]*")
BTIH_RE = re.compile(r"btih:([a-zA-Z0-9]+)", re.I)
QUALITY_RE = re.compile(r"\b(2160p|1080p|720p|480p)\b", re.I)
SEASON_EPISODE_RE = re.compile(r"\bS(\d{1,2})E(\d{1,3})\b", re.I)
SEASON_X_RE = re.compile(r"\b(\d{1,2})x(\d{1,3})\b", re.I)
SEASON_S_RE = re.compile(r"\bS(\d{1,2})\b", re.I)
SEASON_WORD_RE = re.compile(r"Season\s*(\d+)", re.I)
PAGE_HINT_RE = re.compile(r"(/page/\d+/?$|\?page=\d+|&page=\d+)", re.I)
INFO_HASH_RE = re.compile(r"^[0-9a-f]{40}$")
YEAR_RE = re.compile(r"\b(19\d{2}|20\d{2})\b")
TITLE_NOISE_RE = re.compile(
    r"^(s\d{1,2}(e\d{1,3})?|e\d{1,3}|season|complete|vol\.?|2160p|1080p|720p|480p|"
    r"x264|x265|h264|h265|hevc|avc|bluray|blu[-.]ray|brrip|bdrip|web[-.]?dl|webrip|web|"
    r"hdtv|dvdrip|dvd|xvid|divx|aac|ac3|ddp?\d|\dbit|proper|repack|extended|remastered|"
    r"internal|multi|dubbed|hdr|10bit)$",
    re.I,
)
CINEMETA_SEARCH_URL = (
    "https://v3-cinemeta.strem.io/catalog/{type}/top/search={query}.json"
)

ASSET_EXT = (
    ".css", ".js", ".json", ".xml", ".rss", ".jpg", ".jpeg", ".png", ".gif",
    ".webp", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".zip", ".rar", ".7z",
    ".pdf", ".mp4", ".mkv", ".avi",
)
SKIP_SCHEMES = ("#", "javascript:", "mailto:", "tel:", "data:")

QUALITY_RANK = {"2160p": 4, "1080p": 3, "720p": 2, "480p": 1, "Default": 0}

# apibay.org video categories: 201 Movies, 202 Movies DVDR, 205 TV Shows,
# 207 HD Movies, 208 HD TV Shows.
APIB_CATEGORY_TYPES = {
    "201": "movie",
    "202": "movie",
    "205": "series",
    "207": "movie",
    "208": "series",
}

# Public trackers added to every magnet built from an apibay infohash.
APIB_TRACKERS = (
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.demonii.com:1337/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://exodus.desync.com:6969/announce",
)

DEFAULT_CONFIG = {
    "max_pages_per_seed": 3,
    "request_delay_sec": 1.0,
    "request_timeout_sec": 15,
    "user_agent": "StreamTOR-CatalogBot/1.0",
    "post_url_regex": r"^https?://[^/]+/(?!page/|category/|tag/|author/|"
                      r"wp-content/|wp-admin/|login|search|feed)"
                      r"[a-zA-Z0-9._-]+/?$",
    "apibay": {
        "enabled": True,
        "api_base": "https://apibay.org",
        "categories": ["201", "202", "205", "207", "208"],
        "queries": ["1080p", "2160p", "720p"],
        "max_results_per_query": 100,
        "min_seeders": 1,
        "max_new_items_per_run": 300,
        "request_delay_sec": 1.5,
        "retry_delay_sec": 10,
        "resolve_missing_imdb": True,
        "cinemeta_search_url": CINEMETA_SEARCH_URL,
    },
}


# --- Helpers --------------------------------------------------------------


def now_iso() -> str:
    return dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load_json(path: Path, default):
    if not path.exists():
        return default
    with path.open("r", encoding="utf-8") as handle:
        text = handle.read().strip()
    if not text:
        return default
    return json.loads(text)


def load_config(path: Path = CONFIG_FILE) -> dict:
    config = dict(DEFAULT_CONFIG)
    loaded = load_json(path, {}) or {}
    config.update(loaded)
    config["apibay"] = {**DEFAULT_CONFIG["apibay"], **(loaded.get("apibay") or {})}
    return config


def load_seeds(path: Path = SEED_FILE) -> list[str]:
    if not path.exists():
        return []
    seeds = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        seeds.append(line)
    return seeds


def netloc_of(url: str) -> str:
    return (urllib.parse.urlsplit(url).hostname or "").lower()


def clean_url(url: str) -> str:
    return urllib.parse.urldefrag(url)[0]


def get_html(session: requests.Session, url: str, cfg: dict) -> str:
    """Fetch one page. Kept small so tests can replace it."""
    response = session.get(
        url,
        timeout=cfg.get("request_timeout_sec", 15),
        headers={"User-Agent": cfg.get("user_agent", "StreamTOR-CatalogBot/1.0")},
    )
    response.raise_for_status()
    if not response.encoding or response.encoding.lower() == "iso-8859-1":
        response.encoding = response.apparent_encoding or "utf-8"
    return response.text


def infohash_of(magnet: str) -> str:
    match = BTIH_RE.search(magnet)
    return match.group(1).lower() if match else ""


def parse_quality(text: str) -> str:
    match = QUALITY_RE.search(text or "")
    return match.group(1).lower() if match else "Default"


def classify(text: str) -> tuple[bool, int | None, int | None]:
    """Return (is_series, season, episode) for a title or dn string."""
    season = None
    episode = None

    match = SEASON_EPISODE_RE.search(text or "")
    if not match:
        match = SEASON_X_RE.search(text or "")
    if match:
        season = int(match.group(1))
        episode = int(match.group(2))

    if season is None:
        match = SEASON_S_RE.search(text or "")
        if match:
            season = int(match.group(1))
        else:
            match = SEASON_WORD_RE.search(text or "")
            if match:
                season = int(match.group(1))

    is_series = bool(
        SEASON_EPISODE_RE.search(text or "")
        or SEASON_S_RE.search(text or "")
        or SEASON_WORD_RE.search(text or "")
    )
    return is_series, season, episode


def display_name_of(magnet: str) -> str:
    query = magnet.split("?", 1)[1] if "?" in magnet else ""
    params = urllib.parse.parse_qs(query)
    names = params.get("dn") or [""]
    return urllib.parse.unquote_plus(names[0])


# --- apibay.org -----------------------------------------------------------


def apibay_query_url(api_base: str, query: str, category_id: str) -> str:
    """Build one search URL: /q.php?q=<QUERY>&cat=<CATEGORY_ID>."""
    return f"{api_base.rstrip('/')}/q.php?" + urllib.parse.urlencode(
        {"q": query, "cat": category_id}
    )


def load_apibay_queries(
    config: dict, path: Path = APIB_QUERIES_FILE
) -> list[str]:
    """Search terms from config.json plus one per line in apibay_queries.txt."""
    queries: list[str] = []
    for raw in config.get("apibay", {}).get("queries") or []:
        queries.append(str(raw).strip())
    if path.exists():
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line and not line.startswith("#"):
                queries.append(line)
    unique: list[str] = []
    seen_lower: set[str] = set()
    for query in queries:
        if not query or query.lower() in seen_lower:
            continue
        seen_lower.add(query.lower())
        unique.append(query)
    return unique


def clean_title(name: str) -> str:
    """Turn a torrent name into a plain title for a metadata search.

    'Breaking.Bad.S01E02.1080p.WEB-DL-x265' -> 'Breaking Bad'
    """
    text = re.sub(r"[\[\](){}]", " ", name or "")
    text = text.replace(".", " ").replace("_", " ").replace("-", " ")
    year = YEAR_RE.search(text)
    if year:
        text = text[: year.start()]
    words: list[str] = []
    for word in text.split():
        token = word.strip(" ,;:")
        if not token:
            continue
        if TITLE_NOISE_RE.match(token):
            break
        words.append(token)
    return " ".join(words).strip(" ,;:")


def normalize_title(text: str) -> str:
    return re.sub(r"[^a-z0-9]+", " ", (text or "").lower()).strip()


def magnet_of_apibay(item: dict, trackers: tuple[str, ...] = APIB_TRACKERS) -> str:
    """Build a magnet link from an apibay result item."""
    info_hash = str(item.get("info_hash", "")).strip().lower()
    name = str(item.get("name", "")).strip()
    parts = [f"xt=urn:btih:{info_hash}"]
    if name:
        parts.append("dn=" + urllib.parse.quote(name))
    for tracker in trackers:
        parts.append("tr=" + urllib.parse.quote(tracker, safe=":/"))
    return "magnet:?" + "&".join(parts)


def streams_from_apibay(item: dict, type_hint: str) -> list[dict]:
    """Turn one apibay result item into one catalog stream."""
    name = str(item.get("name", ""))
    quality = parse_quality(name)
    magnet = magnet_of_apibay(item)
    is_series, season, episode = classify(name)
    if type_hint == "series":
        is_series = True

    if not is_series:
        return [{"label": quality, "magnet": magnet}]

    is_pack = episode is None
    if is_pack:
        label = f"Season {season} ({quality})" if season else f"Season Pack ({quality})"
    else:
        label = f"S{season:02d}E{episode:02d} ({quality})"
    return [
        {
            "label": label,
            "season": season,
            "episode": episode,
            "is_season_pack": is_pack,
            "magnet": magnet,
        }
    ]


def merge_streams(
    catalog: dict, imdb_id: str, streams: list[dict], type_hint: str | None = None
) -> int:
    """Add new streams under one IMDb ID. Return how many streams were new."""
    item = None
    for candidate in catalog.get("items", []):
        if candidate.get("imdb_id") == imdb_id:
            item = candidate
            break
    if item is None:
        item = {"imdb_id": imdb_id, "type": type_hint or "movie", "streams": []}
        catalog.setdefault("items", []).append(item)
    elif type_hint == "series":
        item["type"] = "series"

    known = {infohash_of(s.get("magnet", "")) for s in item["streams"]}
    added = 0
    for stream in streams:
        hash_value = infohash_of(stream["magnet"])
        if not hash_value or hash_value in known:
            continue
        known.add(hash_value)
        item["streams"].append(stream)
        added += 1

    if any("season" in s for s in item["streams"]):
        item["type"] = "series"
    return added


# --- Crawler --------------------------------------------------------------


class Crawler:
    def __init__(self, config: dict, log=print):
        self.cfg = {**DEFAULT_CONFIG, **config}
        self.post_re = re.compile(self.cfg["post_url_regex"])
        self.max_pages = max(1, int(self.cfg.get("max_pages_per_seed", 3)))
        self.delay = max(0.0, float(self.cfg.get("request_delay_sec", 1.0)))
        self.log = log
        self.session = requests.Session()

    # -- discovery ---------------------------------------------------------

    def _get(self, url: str) -> str:
        if self.delay:
            time.sleep(self.delay)
        return get_html(self.session, url, self.cfg)

    def _listing_pages(self, seed: str) -> list[str]:
        """Seed page plus paginated pages, up to max_pages_per_seed."""
        pages: list[str] = []
        queue = [clean_url(seed)]
        seen_seed_pages: set[str] = set()
        host = netloc_of(seed)

        while queue and len(pages) < self.max_pages:
            url = queue.pop(0)
            if url in seen_seed_pages:
                continue
            seen_seed_pages.add(url)
            try:
                html = self._get(url)
            except Exception as exc:  # noqa: BLE001 - network errors must not stop the run
                self.log(f"  listing failed: {url} ({exc})")
                continue
            pages.append(url)

            if len(pages) >= self.max_pages:
                break

            for candidate in self._pagination_links(html, url):
                if netloc_of(candidate) != host:
                    continue
                if candidate not in seen_seed_pages and candidate not in queue:
                    queue.append(candidate)
        return pages

    def _pagination_links(self, html: str, page_url: str) -> list[str]:
        soup = BeautifulSoup(html, "html.parser")
        found: list[str] = []
        for anchor in soup.find_all("a", href=True):
            href = anchor["href"].strip()
            if not href or href.startswith(SKIP_SCHEMES):
                continue
            full = clean_url(urllib.parse.urljoin(page_url, href))
            if "next" in (anchor.get("rel") or []) or PAGE_HINT_RE.search(full):
                found.append(full)
        return found

    def _post_links(self, html: str, page_url: str, host: str) -> list[str]:
        soup = BeautifulSoup(html, "html.parser")
        found: list[str] = []
        for anchor in soup.find_all("a", href=True):
            href = anchor["href"].strip()
            if not href or href.startswith(SKIP_SCHEMES):
                continue
            full = clean_url(urllib.parse.urljoin(page_url, href))
            parts = urllib.parse.urlsplit(full)
            if parts.scheme not in ("http", "https"):
                continue
            if (parts.hostname or "").lower() != host:
                continue
            if full.rstrip("/") == page_url.rstrip("/"):
                continue
            if parts.path.lower().endswith(ASSET_EXT):
                continue
            if not self.post_re.match(full):
                continue
            found.append(full)
        return found

    # -- extraction --------------------------------------------------------

    def _streams_from_post(self, html: str, page_url: str) -> tuple[str, list[dict]]:
        """Return (imdb_id, streams) for one post page."""
        text = html.replace("&amp;", "&")
        imdb_ids = IMDB_RE.findall(text)
        imdb_id = imdb_ids[0] if imdb_ids else ""

        soup = BeautifulSoup(html, "html.parser")
        page_title = soup.title.get_text(strip=True) if soup.title else ""

        magnets: list[str] = []
        seen_hashes: set[str] = set()
        for raw in MAGNET_RE.findall(text):
            hash_value = infohash_of(raw)
            if not hash_value or hash_value in seen_hashes:
                continue
            seen_hashes.add(hash_value)
            magnets.append(raw)

        streams: list[dict] = []
        for magnet in magnets:
            name = display_name_of(magnet)
            haystack = f"{name} {page_title}"
            quality = parse_quality(name) if parse_quality(name) != "Default" else parse_quality(haystack)
            is_series, season, episode = classify(haystack)

            if is_series:
                is_pack = episode is None
                if is_pack:
                    label = f"Season {season} ({quality})" if season else f"Season Pack ({quality})"
                else:
                    label = f"S{season:02d}E{episode:02d} ({quality})"
                streams.append(
                    {
                        "label": label,
                        "season": season,
                        "episode": episode,
                        "is_season_pack": is_pack,
                        "magnet": magnet,
                    }
                )
            else:
                streams.append({"label": quality, "magnet": magnet})

        return imdb_id, streams

    # -- merge -------------------------------------------------------------

    def _merge(
        self,
        catalog: dict,
        imdb_id: str,
        streams: list[dict],
        type_hint: str | None = None,
    ) -> int:
        """Add new streams to the catalog. Return how many streams were new."""
        return merge_streams(catalog, imdb_id, streams, type_hint)

    # -- run ---------------------------------------------------------------

    def run(self, seeds: list[str], seen: dict, catalog: dict) -> dict:
        stats = {
            "seeds": len(seeds),
            "listing_pages": 0,
            "post_links": 0,
            "skipped": 0,
            "fetched": 0,
            "new_streams": 0,
            "unmatched": 0,
        }
        unmatched: list[str] = []

        post_urls: list[str] = []
        for seed in seeds:
            pages = self._listing_pages(seed)
            stats["listing_pages"] += len(pages)
            host = netloc_of(seed)
            for page in pages:
                try:
                    html = self._get(page)
                except Exception as exc:  # noqa: BLE001
                    self.log(f"  listing failed: {page} ({exc})")
                    continue
                post_urls.extend(self._post_links(html, page, host))

        unique: list[str] = []
        for url in post_urls:
            if url not in unique:
                unique.append(url)
        stats["post_links"] = len(unique)
        self.log(f"{len(unique)} post links found on {stats['listing_pages']} listing pages")

        for url in unique:
            if url in seen:
                stats["skipped"] += 1
                continue
            try:
                html = self._get(url)
            except Exception as exc:  # noqa: BLE001
                stats["unmatched"] += 1
                unmatched.append(f"{now_iso()} {url} | fetch failed: {exc}")
                continue

            stats["fetched"] += 1
            imdb_id, streams = self._streams_from_post(html, url)
            if not imdb_id:
                stats["unmatched"] += 1
                unmatched.append(f"{now_iso()} {url} | no IMDb ID (tt1234567)")
                continue
            if not streams:
                stats["unmatched"] += 1
                unmatched.append(f"{now_iso()} {url} | no magnet link")
                continue

            stats["new_streams"] += self._merge(catalog, imdb_id, streams)
            # Only successful pages are marked seen. Pages without a magnet or an
            # IMDb ID are logged and retried on the next run, in case the post is
            # edited later.
            seen[url] = now_iso()

        return {"stats": stats, "unmatched": unmatched}


class ApibaySource:
    """Read torrents from the apibay.org search API and merge them in.

    Every query runs once per configured category ID. Items carry their own
    infohash and usually their own IMDb ID. Items without an IMDb ID are logged
    to unmatched.log and skipped, because the catalog is keyed by IMDb ID.

    No seen-list is kept here: the merge ignores infohashes that are already in
    the catalog, so a repeat run costs only the search requests.
    """

    def __init__(self, config: dict, log=print, cache_path: Path = IMDB_CACHE_FILE):
        self.opts = {**DEFAULT_CONFIG["apibay"], **(config.get("apibay") or {})}
        self.request_cfg = {
            "request_timeout_sec": config.get("request_timeout_sec", 15),
            "user_agent": config.get("user_agent", "StreamTOR-CatalogBot/1.0"),
        }
        self.delay = max(0.0, float(self.opts.get("request_delay_sec", 1.5)))
        self.retry_delay = max(0.0, float(self.opts.get("retry_delay_sec", 10)))
        self.resolve = bool(self.opts.get("resolve_missing_imdb", True))
        self.search_url = str(self.opts.get("cinemeta_search_url") or CINEMETA_SEARCH_URL)
        self.cache_path = Path(cache_path)
        self.imdb_cache: dict = (load_json(self.cache_path, {}) or {}) if self.resolve else {}
        self.cache_dirty = False
        self.cinemeta_requests = 0
        self.imdb_resolved = 0
        self.log = log
        self.session = requests.Session()

    def _fetch_json(self, url: str):
        """Return parsed JSON. Retry once when apibay says rate limited."""
        last_error = "unknown error"
        for attempt in (1, 2):
            if self.delay:
                time.sleep(self.delay)
            try:
                text = get_html(self.session, url, self.request_cfg)
                data = json.loads(text)
                if not isinstance(data, (list, dict)):
                    raise ValueError("response is not JSON")
                return data
            except Exception as exc:  # noqa: BLE001 - network errors must not stop the run
                last_error = str(exc)
                if attempt == 1 and ("429" in last_error or "Too Many" in last_error):
                    self.log(f"  rate limited, retrying in {self.retry_delay:.0f}s")
                    time.sleep(self.retry_delay)
                    continue
                break
        raise RuntimeError(last_error)

    def _fetch(self, url: str) -> list[dict]:
        data = self._fetch_json(url)
        if not isinstance(data, list):
            raise RuntimeError("response is not a JSON list")
        return data

    # -- Cinemeta title lookup --------------------------------------------

    def _cinemeta_lookup(self, name: str, type_hint: str) -> str:
        """Find the IMDb ID of a torrent name through the Cinemeta search API.

        Only an exact (punctuation- and case-insensitive) title match is
        accepted, so a wrong film with a similar name is never written into the
        catalog. Positive matches are cached in imdb_cache.json.
        """
        title = clean_title(name)
        wanted = normalize_title(title)
        if not wanted:
            return ""
        key = f"{type_hint}|{wanted}"
        if key in self.imdb_cache:
            return str(self.imdb_cache[key] or "")

        url = self.search_url.format(type=type_hint, query=urllib.parse.quote(title))
        try:
            data = self._fetch_json(url)
            self.cinemeta_requests += 1
        except Exception as exc:  # noqa: BLE001
            self.log(f"  cinemeta lookup failed: {title!r} ({exc})")
            return ""

        metas = data.get("metas") if isinstance(data, dict) else None
        for meta in metas or []:
            if not isinstance(meta, dict):
                continue
            imdb_id = str(meta.get("imdb_id") or meta.get("id") or "").strip()
            if not IMDB_RE.fullmatch(imdb_id):
                continue
            if normalize_title(str(meta.get("name", ""))) != wanted:
                continue
            self.imdb_cache[key] = imdb_id
            self.cache_dirty = True
            self.imdb_resolved += 1
            return imdb_id
        return ""

    def save_cache(self) -> None:
        if not self.resolve or not self.cache_dirty:
            return
        self.cache_path.write_text(
            json.dumps(self.imdb_cache, indent=2, sort_keys=True, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )

    def run(self, queries: list[str], catalog: dict) -> dict:
        categories = [str(c) for c in self.opts.get("categories") or []]
        max_items = max(1, int(self.opts.get("max_new_items_per_run", 300)))
        max_results = max(1, int(self.opts.get("max_results_per_query", 100)))
        min_seeders = max(0, int(self.opts.get("min_seeders", 1)))

        stats = {
            "queries": len(queries),
            "requests": 0,
            "results": 0,
            "new_streams": 0,
            "no_imdb": 0,
            "failed": 0,
            "imdb_resolved": 0,
            "cinemeta_requests": 0,
        }
        unmatched: list[str] = []
        self.cinemeta_requests = 0
        self.imdb_resolved = 0

        for query in queries:
            if stats["new_streams"] >= max_items:
                self.log(f"  apibay limit of {max_items} new streams reached, stopping")
                break
            for category_id in categories:
                url = apibay_query_url(self.opts.get("api_base", "https://apibay.org"), query, category_id)
                try:
                    items = self._fetch(url)
                except Exception as exc:  # noqa: BLE001
                    stats["failed"] += 1
                    unmatched.append(f"{now_iso()} apibay {url} | fetch failed: {exc}")
                    self.log(f"  apibay failed: {url} ({exc})")
                    continue
                stats["requests"] += 1

                for item in items[:max_results]:
                    if stats["new_streams"] >= max_items:
                        break
                    info_hash = str(item.get("info_hash", "")).strip().lower()
                    name = str(item.get("name", "")) or ""
                    if not INFO_HASH_RE.match(info_hash) or name.lower() == "no results returned":
                        continue
                    try:
                        if int(item.get("seeders") or 0) < min_seeders:
                            continue
                    except (TypeError, ValueError):
                        pass

                    stats["results"] += 1
                    item_category = str(item.get("category") or category_id)
                    type_hint = APIB_CATEGORY_TYPES.get(item_category, "movie")

                    imdb_id = str(item.get("imdb") or "").strip()
                    if not IMDB_RE.fullmatch(imdb_id):
                        if IMDB_RE.fullmatch(query.strip()):
                            imdb_id = query.strip()
                        elif self.resolve:
                            imdb_id = self._cinemeta_lookup(name, type_hint)

                    if not IMDB_RE.fullmatch(imdb_id):
                        stats["no_imdb"] += 1
                        unmatched.append(
                            f"{now_iso()} apibay id={item.get('id')} | no IMDb ID: {name}"
                        )
                        continue

                    streams = streams_from_apibay(item, type_hint)
                    added = merge_streams(catalog, imdb_id, streams, type_hint)
                    if added:
                        stats["new_streams"] += added
            self.log(
                f"  apibay query {query!r}: {stats['new_streams']} new streams so far"
            )

        stats["imdb_resolved"] = self.imdb_resolved
        stats["cinemeta_requests"] = self.cinemeta_requests
        self.save_cache()
        return {"stats": stats, "unmatched": unmatched}


def sort_catalog(catalog: dict) -> None:
    """Stable order, so git diffs stay small."""
    catalog["items"].sort(key=lambda item: item.get("imdb_id", ""))
    for item in catalog["items"]:
        item["streams"].sort(
            key=lambda s: (
                s.get("season") or 0,
                s.get("episode") if s.get("episode") is not None else -1,
                -QUALITY_RANK.get(s.get("label", "").split("(")[-1].rstrip(")"), 0),
                infohash_of(s.get("magnet", "")),
            )
        )


def validate_catalog(catalog: dict) -> list[str]:
    """Return a list of problems. Empty list means the catalog is valid."""
    errors: list[str] = []
    if catalog.get("version") != 1:
        errors.append("version must be 1")
    if not isinstance(catalog.get("items"), list):
        errors.append("items must be a list")
        return errors

    for index, item in enumerate(catalog["items"]):
        where = f"items[{index}]"
        imdb_id = str(item.get("imdb_id", ""))
        if not IMDB_RE.fullmatch(imdb_id):
            errors.append(f"{where}.imdb_id is not a valid IMDb ID: {imdb_id!r}")
        if item.get("type") not in ("movie", "series"):
            errors.append(f"{where}.type must be 'movie' or 'series'")
        streams = item.get("streams")
        if not isinstance(streams, list) or not streams:
            errors.append(f"{where}.streams is empty")
            continue
        hashes: set[str] = set()
        for s_index, stream in enumerate(streams):
            swhere = f"{where}.streams[{s_index}]"
            if not str(stream.get("label", "")).strip():
                errors.append(f"{swhere}.label is empty")
            magnet = str(stream.get("magnet", ""))
            if not magnet.startswith("magnet:?xt=urn:btih:") or not infohash_of(magnet):
                errors.append(f"{swhere}.magnet is invalid")
                continue
            hash_value = infohash_of(magnet)
            if hash_value in hashes:
                errors.append(f"{swhere} duplicates infohash {hash_value}")
            hashes.add(hash_value)
            if item.get("type") == "series":
                if "season" not in stream:
                    errors.append(f"{swhere}.season is missing")
                if "is_season_pack" not in stream:
                    errors.append(f"{swhere}.is_season_pack is missing")
    return errors


def main() -> int:
    config = load_config()
    seeds = load_seeds()
    apibay_cfg = config.get("apibay") or {}
    apibay_queries = load_apibay_queries(config) if apibay_cfg.get("enabled", True) else []
    if not seeds and not apibay_queries:
        print("No seeds in seed_urls.txt and no apibay queries. Nothing to do.")
        return 0

    seen = load_json(SEEN_FILE, {}) or {}
    catalog = load_json(CATALOG_FILE, None) or {"version": 1, "updated_at": now_iso(), "items": []}
    catalog.setdefault("items", [])
    unmatched: list[str] = []

    stats = {
        "seeds": 0,
        "listing_pages": 0,
        "post_links": 0,
        "skipped": 0,
        "fetched": 0,
        "new_streams": 0,
        "unmatched": 0,
    }

    if seeds:
        result = Crawler(config).run(seeds, seen, catalog)
        stats.update(result["stats"])
        unmatched.extend(result["unmatched"])

    if apibay_queries:
        print(f"apibay: {len(apibay_queries)} queries x "
              f"{len(apibay_cfg.get('categories') or [])} categories")
        result = ApibaySource(config).run(apibay_queries, catalog)
        stats["apibay_requests"] = result["stats"]["requests"]
        stats["apibay_results"] = result["stats"]["results"]
        stats["apibay_new_streams"] = result["stats"]["new_streams"]
        stats["apibay_no_imdb"] = result["stats"]["no_imdb"]
        stats["apibay_imdb_resolved"] = result["stats"]["imdb_resolved"]
        stats["new_streams"] += result["stats"]["new_streams"]
        unmatched.extend(result["unmatched"])

    sort_catalog(catalog)
    catalog["version"] = 1
    catalog["updated_at"] = now_iso()

    errors = validate_catalog(catalog)
    if errors:
        print("Catalog validation failed. Files were not written:")
        for error in errors[:20]:
            print(f"  - {error}")
        return 1

    CATALOG_FILE.write_text(json.dumps(catalog, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    SEEN_FILE.write_text(json.dumps(seen, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    if unmatched:
        with UNMATCHED_LOG.open("a", encoding="utf-8") as handle:
            for line in unmatched:
                handle.write(line + "\n")

    template = (
        "Done. seeds={seeds} listing_pages={listing_pages} post_links={post_links} "
        "skipped={skipped} fetched={fetched} unmatched={unmatched} new_streams={new_streams}"
    )
    if apibay_queries:
        template += (
            " apibay_requests={apibay_requests} apibay_results={apibay_results}"
            " apibay_imdb_resolved={apibay_imdb_resolved} apibay_new_streams={apibay_new_streams}"
            " apibay_no_imdb={apibay_no_imdb}"
        )
    print(template.format(items=len(catalog["items"]), **stats))
    return 0


if __name__ == "__main__":
    sys.exit(main())
