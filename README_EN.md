# NasStream

**English** | [简体中文](README.md) | [Deployment Guide (Docker / Reverse Proxy / NAS)](DEPLOY.md)

**A lightweight, ultra-fast self-hosted NAS video streaming hub** — Python backend + Web waterfall/vertical feed UI + native Android Kotlin/Jetpack Compose client.

NasStream is built for personal NAS libraries that mix **short clips and long-form videos** (phone recordings, family videos, documentaries, movies, Blu-ray `.m2ts`, curated clips). It launches in milliseconds, requires zero heavy indexing servers, and works seamlessly across LAN and WAN.

---

## Key Features

- **Zero-Config & Multi-Library Support**: Point `NASSTREAM_MEDIA_DIR=/media` to start immediately, or configure multiple libraries in `config.yaml` with `kind: short | library` and `readonly: true` protection.
- **Fast Multi-Threaded Streaming**: HTTP/1.1 with `Range 206` seeking, SSD thumbnail caching, and stale-while-revalidate (SWR) snapshots — minimal RAM/CPU footprint even on low-power NAS boxes (Intel N5105/N100, Raspberry Pi).
- **Dual Browse Modes (Web + Native Android App)**:
  - **Card Grid & Masonry Waterfall**: Auto-aggregated channels, genres, cast, and directory filters.
  - **Full-Screen Vertical Feed**: Gesture controls for brightness, volume, seek, and `2.0x` hold-to-boost.
  - **Blu-ray `.m2ts` Lossless Remux**: Direct video-stream copy with AAC audio remux (`/remux/`), plus VAAPI/software `/transcode/` fallback.
- **Kodi / Emby Sidecar Friendly**: Automatically reads existing `.nfo` metadata, `poster`/`fanart` images, and external `.srt`/`.vtt`/`.ass` subtitles.
- **Optional Real-Time AI Bilingual Subtitles**: Plug in any Whisper-compatible ASR endpoint and OpenAI-compatible LLM (OpenAI, DeepSeek, local Ollama, etc.) for on-demand 30s chunked subtitles with local caching.
- **Permanent Watch History & Safe Auto-Cleanup (Opt-In)**:
  - SQLite WAL database tracks watch history, resume timestamps, 👍 likes, and ⭐ favorites across devices.
  - Optional auto-cleanup removes watched videos older than N days that are neither liked nor favorited — **disabled (`enabled: false`, `dry_run: true`) by default**, never touches unwatched items or `readonly: true` libraries, and permanently keeps history entries & cover thumbnails.
- **Isolated Temporary H5 Share Links**: Generate expiring share links (`/s/<token>`) for individual videos without exposing your library.
- **LAN/WAN Auto-Switch & Self-Hosted OTA**: The Android client automatically prefers direct LAN over Wi-Fi and falls back to token-protected HTTPS on cellular networks, with SHA-256 verified in-app updates.

---

## Quick Start (Docker Compose)

1. Clone the repository:
   ```bash
   git clone https://github.com/xiaobao1114/NasStream.git
   cd NasStream
   ```
2. Edit `docker-compose.yml` and set your host media directory:
   ```yaml
   volumes:
     - /path/to/your/videos:/media
     - ./data:/data
   ```
3. Start the container:
   ```bash
   docker compose up -d
   ```
4. Open `http://<YOUR_NAS_IP>:18888` in your browser!

Or use the quick-deploy helper script (supports both Docker and bare Python):

```bash
./deploy.sh --media-dir /path/to/your/videos --port 18888 --mode docker
# Or bare Python (requires Python 3.9+ and ffmpeg):
./deploy.sh --media-dir /path/to/your/videos --port 18888 --mode python --readonly
```

---

## Configuration (`config.yaml`)

Copy `config.example.yaml` to `config.yaml` to customize multiple libraries, API token authentication, isolated share domains, AI subtitles, or auto-cleanup policies.

All settings can also be overridden via environment variables (`NASSTREAM_CONFIG`, `NASSTREAM_PORT`, `NASSTREAM_DATA_DIR`, `NASSTREAM_API_TOKEN`, `NASSTREAM_MEDIA_DIR`, `NASSTREAM_SHARE_BASE_URL`).

---

## Android Client

- Download the prebuilt APK from **GitHub Releases**, or build from source:
  ```bash
  cd android
  ./gradlew assembleDebug
  ```
- Open the app → **Settings (我的)** → enter your LAN URL (e.g., `http://192.168.1.100:18888`), optional remote HTTPS URL, and optional API token → tap **Save & Test**.

---

## License

Released under the [MIT License](LICENSE).
