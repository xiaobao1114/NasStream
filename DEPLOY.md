# NasStream 详细部署指南

本文档涵盖 **飞牛 fnOS**、**群晖 Synology**、**Unraid**、**Docker Compose**、**Linux 裸机 (systemd)** 部署，以及 **HTTPS 公网反代 + 独立临时分享域名安全隔离** 的生产级配置方案。

---

## 1. 通用 Docker Compose 部署（推荐）

### 单目录零配置模式
直接修改 `docker-compose.yml` 中的媒体路径并启动：
```bash
docker compose up -d
```

### 多媒体库 `config.yaml` 模式
1. 复制并编辑配置文件：
   ```bash
   cp config.example.yaml config.yaml
   ```
2. 修改 `docker-compose.yml`：
   ```yaml
   services:
     nasstream:
       build: .
       image: nasstream:latest
       container_name: nasstream
       restart: unless-stopped
       ports:
         - "18888:18888"
       environment:
         - NASSTREAM_CONFIG=/app/config.yaml
         - TZ=Asia/Shanghai
       volumes:
         - ./config.yaml:/app/config.yaml:ro
         - ./data:/data
         - /mnt/ssd/clips:/media/clips:rw
         - /mnt/hdd/movies:/media/library:ro
       # 如需 Intel/AMD 核显硬解转码（/transcode/），取消下方注释：
       # devices:
       #   - /dev/dri:/dev/dri
   ```
3. 重建并启动：
   ```bash
   docker compose up -d --build
   ```

---

## 2. 主流 NAS 平台部署要点

### 飞牛 fnOS
1. 在 fnOS 文件管理中创建配置与数据目录（建议放在 SSD 卷，例如 `/vol1/docker/nasstream`）。
2. 将本项目上传或 `git clone` 到该目录，修改 `docker-compose.yml` 的媒体卷映射（如 `/vol1/videos:/media/library:ro`）。
3. 在 fnOS **Docker → Compose → 新增项目** 中指向该目录并启动，或 SSH 执行 `docker compose up -d`。
4. 飞牛内置核显驱动时，可映射 `/dev/dri:/dev/dri` 开启 VAAPI 硬件转码回退。

### 群晖 Synology (Container Manager)
1. 打开 **Container Manager → 项目 → 新增**，选择存放 `docker-compose.yml` 的共享文件夹（如 `/volume1/docker/nasstream`）。
2. 将媒体共享目录（如 `/volume1/video`）映射到容器内 `/media`。
3. 如使用非 root 用户，请确保容器对 `/data` 有读写权限、对 `/media` 至少有读权限。
4. 防火墙放行 TCP `18888`（或仅在局域网放行，公网通过反向代理访问）。

### Unraid
1. 将代码放至 `/mnt/user/appdata/nasstream`。
2. 推荐将 `data_dir` 映射到高速缓存盘（`/mnt/cache/appdata/nasstream/data:/data`），视频库映射到阵列（`/mnt/user/media:/media:ro`）。
3. 可使用 **Compose Manager** 插件直接运行 `docker-compose.yml`。

---

## 3. Linux 裸机部署（Python + systemd）

前置依赖：`python3` (3.9+)、`ffmpeg`（含 `ffprobe`）。

```bash
# Debian / Ubuntu 安装依赖
sudo apt update && sudo apt install -y python3 python3-venv ffmpeg

# 克隆并配置
git clone https://github.com/xiaobao1114/NasStream.git /opt/nasstream
cd /opt/nasstream
cp config.example.yaml config.yaml
# 编辑 config.yaml 中的 libraries 路径与 storage.data_dir

python3 -m venv .venv
.venv/bin/pip install -r server/requirements.txt
```

创建 systemd 服务 `/etc/systemd/system/nasstream.service`：

```ini
[Unit]
Description=NasStream Self-Hosted Video Streaming Hub
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=/opt/nasstream
Environment=NASSTREAM_CONFIG=/opt/nasstream/config.yaml
ExecStart=/opt/nasstream/.venv/bin/python /opt/nasstream/server/web_player.py
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
```

启用并启动：

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now nasstream
sudo systemctl status nasstream
```

---

## 4. 公网 HTTPS 反向代理 + 双域名安全隔离（强烈推荐）

为了安全地在公网使用 NasStream 并向好友分享单个视频，建议配置**两个独立子域名**：
- **私有主库域名**（如 `media.example.com`）：受 `server.api_token` 严格鉴权保护，供你本人的手机 App 和浏览器外出访问。
- **独立分享域名**（如 `share.example.com`）：配置到 `config.yaml` 的 `server.share_public_base_url: "https://share.example.com"`。当请求来自该域名时，NasStream 后端会**强制仅允许访问 `/s/<token>*`**，其他任何路径（首页、`/api/*`、`/video/*`）均直接返回 `403 Forbidden`，彻底防止分享链接泄露你的完整媒体库！

### Caddy 配置示例（自动签发 HTTPS 证书）

```caddyfile
# 1. 私有主库（外出访问，由 NasStream 校验 api_token）
media.example.com {
    reverse_proxy 127.0.0.1:18888 {
        flush_interval -1
    }
}

# 2. 独立临时分享网关（仅放行 /s/*，网关层+应用层双重隔离）
share.example.com {
    @allowed path /s/*
    handle @allowed {
        reverse_proxy 127.0.0.1:18888 {
            flush_interval -1
        }
    }
    handle {
        respond "Forbidden" 403
    }
}
```

### Nginx 配置示例

```nginx
# 1. 私有主库
server {
    listen 443 ssl http2;
    server_name media.example.com;

    ssl_certificate     /etc/ssl/certs/media.example.com.pem;
    ssl_certificate_key /etc/ssl/private/media.example.com.key;

    client_max_body_size 50m;

    location / {
        proxy_pass http://127.0.0.1:18888;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-Host $host;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_buffering off;
        proxy_request_buffering off;
        proxy_read_timeout 3600s;
    }
}

# 2. 独立临时分享网关（仅放行 /s/）
server {
    listen 443 ssl http2;
    server_name share.example.com;

    ssl_certificate     /etc/ssl/certs/share.example.com.pem;
    ssl_certificate_key /etc/ssl/private/share.example.com.key;

    location /s/ {
        proxy_pass http://127.0.0.1:18888;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-Host $host;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_buffering off;
        proxy_read_timeout 3600s;
    }

    location / {
        return 403;
    }
}
```

> **重要**：在反代配置中务必透传 `X-Forwarded-For` / `X-Real-IP` 与 `X-Forwarded-Host`，这样当 `lan_no_auth: true` 时，NasStream 能准确区分公网访客（强制校验 `api_token`）与局域网直连设备（免密直连）。

---

## 5. 可选：定时自动清理 (Cron)

1. 确认 `config.yaml` 中：
   - 重要资料库已设置 `readonly: true`。
   - 需要自动清理的库已设置 `readonly: false`。
   - 先保持 `auto_cleanup.dry_run: true` 进行试跑确认：
     ```bash
     python3 /opt/nasstream/server/auto_cleanup.py --config /opt/nasstream/config.yaml --dry-run
     ```
2. 确认无误后，将 `auto_cleanup.enabled: true`、`auto_cleanup.dry_run: false`，并添加每日凌晨 4 点的定时任务：
   ```cron
   0 4 * * * /opt/nasstream/.venv/bin/python /opt/nasstream/server/auto_cleanup.py --config /opt/nasstream/config.yaml --execute >> /opt/nasstream/data/cleanup.log 2>&1
   ```
   Docker 用户可通过宿主机 cron 调用容器内脚本：
   ```cron
   0 4 * * * docker exec nasstream python3 /app/server/auto_cleanup.py --config /app/config.yaml --execute >> /path/to/data/cleanup.log 2>&1
   ```

---

## 6. 自托管 Android App 内置 OTA 更新

如果你想把新版 APK 直接放进自己的 NAS 让手机一键检查并更新：
1. 将编译好的 APK 放入 `<data_dir>/apks/` 目录（例如 `data/apks/nasstream-v1.1.0.apk`）。
2. 在同目录创建 `data/apks/app_update.json`：
   ```json
   {
     "app_id": "com.nasstream.app",
     "version_code": 2,
     "version_name": "1.1.0",
     "apk_file": "nasstream-v1.1.0.apk",
     "changelog": "- 修复部分视频字幕加载问题\n- 优化瀑布流滚动流畅度",
     "published_at": "2026-05-01 12:00"
   }
   ```
3. 服务端会自动计算并缓存 APK 的 `SHA-256` 摘要，Android 客户端检测到高版本后会自动弹窗提示更新并在安装前校验完整签名哈希。
