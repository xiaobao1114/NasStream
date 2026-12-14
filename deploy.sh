#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MEDIA_DIR=""
DATA_DIR="${SCRIPT_DIR}/data"
PORT="18888"
MODE="docker"
API_TOKEN=""
SHARE_BASE_URL=""
READONLY="false"

usage() {
  cat <<'EOF'
NasStream Quick Deploy Script

Usage:
  ./deploy.sh --media-dir /path/to/videos [options]

Options:
  --media-dir <path>      Path to your video library directory (required)
  --data-dir <path>       Data directory for SQLite DB & thumbnail cache (default: ./data)
  --port <port>           HTTP listen port (default: 18888)
  --mode <docker|python>  Deployment mode: docker (default) or python
  --api-token <token>     Optional remote access token (LAN stays passwordless by default)
  --share-url <url>       Optional public base URL for temporary H5 share links
  --readonly              Mount/configure media library as read-only (recommended for archives)
  -h, --help              Show this help message

Examples:
  ./deploy.sh --media-dir /mnt/nas/videos --port 18888 --mode docker
  ./deploy.sh --media-dir ~/Movies --port 18888 --mode python --readonly
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --media-dir) MEDIA_DIR="$2"; shift 2 ;;
    --data-dir) DATA_DIR="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    --mode) MODE="$2"; shift 2 ;;
    --api-token) API_TOKEN="$2"; shift 2 ;;
    --share-url) SHARE_BASE_URL="$2"; shift 2 ;;
    --readonly) READONLY="true"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$MEDIA_DIR" ]]; then
  echo "ERROR: --media-dir is required." >&2
  usage
  exit 1
fi

if [[ ! -d "$MEDIA_DIR" ]]; then
  echo "ERROR: Media directory does not exist: $MEDIA_DIR" >&2
  exit 1
fi

MEDIA_DIR="$(cd "$MEDIA_DIR" && pwd)"
mkdir -p "$DATA_DIR"
DATA_DIR="$(cd "$DATA_DIR" && pwd)"

CONFIG_FILE="${SCRIPT_DIR}/config.yaml"
if [[ ! -f "$CONFIG_FILE" ]]; then
  echo "[NasStream] Generating ${CONFIG_FILE} ..."
  if [[ "$MODE" == "docker" ]]; then
    CFG_MEDIA_PATH="/media"
    CFG_DATA_PATH="/data"
  else
    CFG_MEDIA_PATH="$MEDIA_DIR"
    CFG_DATA_PATH="$DATA_DIR"
  fi

  cat > "$CONFIG_FILE" <<EOF
server:
  host: "0.0.0.0"
  port: ${PORT}
  api_token: "${API_TOKEN}"
  lan_no_auth: true
  share_public_base_url: "${SHARE_BASE_URL}"

storage:
  data_dir: "${CFG_DATA_PATH}"

libraries:
  - id: "media"
    name: "Media Library"
    path: "${CFG_MEDIA_PATH}"
    kind: "library"
    readonly: ${READONLY}

ai_subtitle:
  enabled: false
  min_duration_sec: 300
  asr_url: ""
  asr_api_key: ""
  llm_url: ""
  llm_api_key: ""
  llm_model: "gpt-4o-mini"

auto_cleanup:
  enabled: false
  days: 7
  protect_liked: true
  protect_favorited: true
  dry_run: true
  qbittorrent:
    enabled: false
    url: ""
    username: ""
    password: ""
EOF
else
  echo "[NasStream] Using existing ${CONFIG_FILE}"
fi

if [[ "$MODE" == "docker" ]]; then
  if ! command -v docker >/dev/null 2>&1; then
    echo "ERROR: docker is not installed. Use --mode python or install Docker first." >&2
    exit 1
  fi
  MOUNT_OPT="rw"
  [[ "$READONLY" == "true" ]] && MOUNT_OPT="ro"

  echo "[NasStream] Building Docker image nasstream:latest ..."
  docker build -t nasstream:latest "$SCRIPT_DIR"

  if docker ps -a --format '{{.Names}}' | grep -qx "nasstream"; then
    echo "[NasStream] Replacing existing container 'nasstream' ..."
    docker rm -f nasstream >/dev/null
  fi

  echo "[NasStream] Starting Docker container 'nasstream' on port ${PORT} ..."
  docker run -d \
    --name nasstream \
    --restart unless-stopped \
    -p "${PORT}:${PORT}" \
    -e "NASSTREAM_CONFIG=/app/config.yaml" \
    -e "NASSTREAM_PORT=${PORT}" \
    -v "${MEDIA_DIR}:/media:${MOUNT_OPT}" \
    -v "${DATA_DIR}:/data" \
    -v "${CONFIG_FILE}:/app/config.yaml:ro" \
    nasstream:latest >/dev/null

  echo "[NasStream] Running! Open: http://localhost:${PORT}"
elif [[ "$MODE" == "python" ]]; then
  if ! command -v python3 >/dev/null 2>&1; then
    echo "ERROR: python3 is not installed." >&2
    exit 1
  fi
  VENV_DIR="${SCRIPT_DIR}/.venv"
  if [[ ! -d "$VENV_DIR" ]]; then
    echo "[NasStream] Creating Python virtual environment at ${VENV_DIR} ..."
    python3 -m venv "$VENV_DIR"
  fi
  echo "[NasStream] Installing dependencies ..."
  "${VENV_DIR}/bin/pip" install -q -r "${SCRIPT_DIR}/server/requirements.txt"

  echo "[NasStream] Starting NasStream server on http://0.0.0.0:${PORT} ..."
  echo "[NasStream] Press Ctrl+C to stop (or run with nohup/systemd for background service)."
  NASSTREAM_CONFIG="$CONFIG_FILE" exec "${VENV_DIR}/bin/python" "${SCRIPT_DIR}/server/web_player.py"
else
  echo "ERROR: Unsupported --mode '${MODE}'. Choose 'docker' or 'python'." >&2
  exit 1
fi
