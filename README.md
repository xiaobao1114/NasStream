# NasStream

[English](README_EN.md) | **简体中文** | [详细部署指南 (fnOS / 群晖 / Unraid / 反代)](DEPLOY.md)

**轻量、极速、零负担的自托管 NAS 私人视频流与瀑布流媒体中心**（Python 单服务后端 + Web 瀑布流/竖刷 UI + 原生 Android Kotlin/Jetpack Compose 客户端）。

> 专为 NAS 里的**混合长短视频库**（手机随手拍、家庭录像、纪录片、电影、蓝光 `.m2ts`、短视频合集）而生：支持毫秒级冷启动、B站风双列/瀑布流、抖音风全屏竖刷、蓝光无损 Remux 直出、可选 AI 实时双语字幕、永久观看历史与断点续播、可选已看未赞自动清理、单条隔离的临时 H5 分享页，以及 App 内外网毫秒级自动切换。

---

## 核心亮点

- **零配置极速启动**：单行 `docker-compose.yml` 挂载媒体目录即可开播，也支持通过 `config.yaml` 灵活编排多个媒体库（区分短视频 `short` 与影视库 `library`，支持 `readonly: true` 只读防误删）。
- **轻量高性能架构**：纯 Python 3 多线程 HTTP/1.1 + `Range 206` 断点流式传输，配合 SSD 封面缓存与 SWR（Stale-While-Revalidate）快照，数千部视频毫秒级秒开；低功耗 NAS（如 N5105 / N100 / 树莓派）CPU 占用极低。
- **双模式观影体验（Web + 原生 Android App）**：
  - **B站风首页**：大横幅 Hero 卡片 + 规整双列 / 自适应瀑布流一键切换 + 演职员/题材/目录频道自动聚合。
  - **抖音风全屏竖刷**：手势切集、左滑亮度/右滑音量/横滑进度、长按 `2.0x` 倍速、离线缓存。
  - **原生 ExoPlayer + FFmpeg 软硬解**：支持 `.mp4 / .mov / .webm / .mkv / .m2ts`，蓝光 `.m2ts` 自动走 `/remux/` 无损视频流直出，兼容异常编码自动回退 `/transcode/`（支持 Intel/AMD VAAPI 硬解）。
- **Kodi / Emby 生态无缝兼容**：直接复用目录内现有的 `.nfo`（标题、简介、演职员、分类标签）、`poster/fanart` 海报背景图及 `.srt / .vtt / .ass` 多语言外挂字幕，无需重复刮削。
- **可选实时 AI 双语字幕**：对接任意 Whisper 兼容 ASR 接口 + OpenAI 兼容 LLM（如 DeepSeek / OpenAI / 本地 Ollama），播放长视频时按 30 秒切片实时生成并预取双语字幕，边看边出且自动本地缓存。
- **永久观看历史 + 智能自动清理（默认安全关闭）**：
  - SQLite WAL 持久化保存跨设备观看历史、断点续播进度、👍 点赞与 ⭐ 收藏。
  - 可选开启自动清理：仅清理「已看过满 N 天且未点赞/未收藏」的**非只读库**视频，未看过永不清理，已清理视频仍永久保留历史记录与 SSD 封面，并可选联动 qBittorrent 清理单文件硬链种子。
- **单条隔离的临时 H5 分享**：一键生成带有效期（24 小时 / 3 天 / 7 天）的独立分享链接 `/s/<token>`，好友免登录在手机浏览器或微信内直接观看，搭配独立分享域名彻底隔离主库。
- **App 内外网无缝切换 + 应用内 OTA 更新**：Wi-Fi 下优先直连局域网，外出 5G 自动切公网 HTTPS + Token 鉴权；支持通过服务端推送新版 APK 并自动校验 SHA-256 覆盖升级。

---

## 与 Emby / Jellyfin 的定位对比

| 特性 | NasStream | Emby / Jellyfin |
| :--- | :--- | :--- |
| **定位** | 轻量极速、长短视频通吃、刷片/整理/分享一体化 | 传统影视海报墙与多用户家庭影院 |
| **短视频 & 混合目录** | 原生瀑布流 + 全屏竖刷（抖音手势） | 体验较重，不适合大量短视频快速浏览 |
| **资源占用** | 极低（Python + SQLite，内存约 30~80MB） | 中等偏高（.NET 运行时 + 独立数据库） |
| **蓝光 `.m2ts` 播放** | `/remux/` 无损视频拷贝 + AAC 实时封装 | 往往触发全量转码或需付费客户端 |
| **实时 AI 双语字幕** | 内置切片流式识别与翻译（按需外接 API） | 需第三方插件或离线批量脚本 |
| **已看未赞自动清理** | 内置（带 `dry_run`、只读库保护、永久历史封面） | 无原生支持 |
| **临时单条 H5 分享** | 内置带过期时间与域名隔离的 `/s/<token>` | 需开账号或全库暴露 |
| **原生 Android 客户端** | 开源免费（Kotlin + Jetpack Compose + Media3） | Emby 客户端需付费解锁 |

---

## 3 分钟快速开始（Docker Compose）

### 方式一：零配置模式（最快，改一行目录即可启动）

```bash
git clone https://github.com/xiaobao1114/NasStream.git
cd NasStream
```

编辑 `docker-compose.yml`，把 `/path/to/your/videos` 改为你 NAS 上的视频目录：

```yaml
    volumes:
      - /path/to/your/videos:/media
      - ./data:/data
```

启动服务：

```bash
docker compose up -d
```

打开浏览器访问 `http://<你的NAS内网IP>:18888` 即可开始刷视频！

### 方式二：一键脚本自定义路径部署（支持 Docker / Python 裸机）

```bash
# Docker 模式（自动生成 config.yaml 并启动容器）
./deploy.sh --media-dir /mnt/nas/videos --port 18888 --mode docker

# Python 裸机模式（需本机已安装 Python 3.9+ 和 ffmpeg）
./deploy.sh --media-dir ~/Movies --port 18888 --mode python --readonly
```

---

## 多媒体库配置与安全指南 (`config.yaml`)

如需管理多个目录、开启只读保护、配置公网令牌或接入 AI 字幕，复制模板并编辑：

```bash
cp config.example.yaml config.yaml
```

核心配置说明：

```yaml
server:
  host: "0.0.0.0"
  port: 18888
  api_token: ""              # 公网访问令牌（留空则不鉴权；配置后支持 Header/Bearer/Cookie 验证）
  lan_no_auth: true          # 即使配置了 api_token，局域网私网 IP 仍免密直连
  share_public_base_url: ""  # 可选：独立的临时分享域名（如 https://share.example.com）

storage:
  data_dir: "./data"         # 建议放 SSD：存放 library_state.db / cache / shares.json / apks

libraries:
  - id: "clips"
    name: "短视频"
    path: "/media/clips"
    kind: "short"            # short：短视频流（自动抽帧）
    readonly: false          # 允许手动/自动清理

  - id: "library"
    name: "影视收藏"
    path: "/media/library"
    kind: "library"          # library：自动解析 Kodi/Emby .nfo、海报、背景图与外挂字幕
    readonly: true           # 只读保护：彻底拒绝任何手动删除或自动清理
```

> **安全提示**：
> - `auto_cleanup.enabled` 默认为 `false`，且 `auto_cleanup.dry_run` 默认为 `true`。只有在你显式将 `enabled: true` 且 `dry_run: false` 后，才会真正执行文件清理。
> - 任意标记为 `readonly: true` 的媒体库，后端在 API 与 CLI 层均会硬拦截删除请求（返回 HTTP 403）。
> - 使用 `config.yaml` 配合 Docker 时，请取消注释 `docker-compose.yml` 中的 `- ./config.yaml:/app/config.yaml:ro` 并移除环境变量 `NASSTREAM_MEDIA_DIR`。

### 自动清理 CLI 与定时任务（可选）

```bash
# 预览将要清理的到期视频（安全只读，不删文件）
python3 server/auto_cleanup.py --config ./config.yaml --dry-run

# 确认无误后执行清理（要求 config.yaml 中 enabled: true）
python3 server/auto_cleanup.py --config ./config.yaml --execute
```

可加入系统 `crontab` 每日定时执行，详见 [DEPLOY.md](DEPLOY.md)。

---

## 可选：实时 AI 双语字幕接入

NasStream 不绑定任何特定 AI 厂商，只要你有 Whisper 兼容的语音转文字（ASR）接口和 OpenAI 兼容的翻译接口，即可开启「边播边出双语字幕」：

```yaml
ai_subtitle:
  enabled: true
  min_duration_sec: 300        # 仅对 >= 5 分钟长视频或 library 类型启用
  default_lang: "auto"
  asr_url: "https://api.openai.com/v1"     # 或自建 faster-whisper-server 地址
  asr_api_key: "sk-..."
  asr_model: "whisper-1"
  llm_url: "https://api.deepseek.com/v1"   # 支持 OpenAI / DeepSeek / Ollama 等
  llm_api_key: "sk-..."
  llm_model: "deepseek-chat"
  target_lang: "Simplified Chinese"
```

播放视频时，点击播放器右上角 **✨ AI 字幕** 胶囊按钮，后端会自动提取当前播放位置附近的 30~45 秒音频并预取下一段，结果自动缓存到 `data/cache/live_subs/`，回拖进度条无需重复识别。

---

## Android 客户端使用与编译

### 1. 安装与连接配置
- 从 GitHub Releases 下载最新 `NasStream-v*.apk`（或自行编译）。
- 打开 App 进入底部 **我的** 页面：
  1. 填写 **内网地址**（例如 `http://192.168.1.100:18888`）。
  2. （可选）填写 **公网 HTTPS 地址**（例如 `https://media.example.com`）与 **远程访问令牌**（与 `config.yaml` 中 `server.api_token` 一致）。
  3. 保持模式为 **自动切换**，点击「保存并测试双路连接」。
  - 在家连 Wi-Fi 时自动毫秒级直连内网；切到 4G/5G 外出时自动无缝切换公网 HTTPS。

### 2. 本地源码编译

```bash
cd android
./gradlew assembleDebug
# 产物位置：android/app/build/outputs/apk/debug/app-debug.apk
```

> 无需任何私有密钥或 `local.properties` 即可直接构建（`media.remote.token` 默认为空字符串，运行时在 App 内配置即可）。

---

## API 概览

| 路径 | 方法 | 说明 |
| :--- | :--- | :--- |
| `/` | `GET` | Web 竖刷 + 瀑布流播放器界面 |
| `/api/config` | `GET` | 客户端只读运行时配置（媒体库列表、AI 字幕与清理状态） |
| `/api/videos` | `GET / HEAD` | 获取全部媒体列表（支持 `?refresh=1` 触发后台刷新） |
| `/api/state` | `GET` | 获取点赞、收藏、观看历史及清理倒计时状态 |
| `/api/watch` | `POST` | 上报观看记录与断点续播秒数 |
| `/api/like`, `/api/favorite` | `POST` | 切换点赞 / 收藏（自动加入免删保护） |
| `/api/sync` | `POST` | 多端点赞 / 收藏双向合并同步 |
| `/api/share` | `POST` | 为指定视频生成带过期时间的临时分享链接 |
| `/s/<token>` | `GET` | 独立 H5 分享播放页（支持 `/stream`、`/poster`、`/sub`） |
| `/api/ai_subtitle` | `POST` | 切片生成实时 AI 双语字幕 |
| `/api/cleanup/run` | `POST` | 预览（`dry_run: true`）或执行到期视频清理 |
| `/api/delete` | `POST` | 删除非只读媒体库中的单个视频（保留历史记录与封面） |
| `/video/<rel>` | `GET` | 原画 `Range 206` 流式直出 |
| `/remux/<rel>` | `GET` | 蓝光 `.m2ts` 等无损视频拷贝 + AAC 实时封装 MP4 流 |
| `/transcode/<rel>` | `GET` | 兼容转码流（优先 Intel/AMD VAAPI 硬解，自动回退软解） |
| `/thumb/<rel>`, `/backdrop/<rel>` | `GET` | SSD 缓存封面图 / 背景图（支持 `ETag / 304`） |
| `/subtitles/<rel>`, `/subtitle/<rel>` | `GET` | 列出与获取外挂字幕轨道 |
| `/api/app-update`, `/download-apk` | `GET` | Android 客户端自托管 OTA 版本检测与 APK 下载 |

---

## 常见问题 (FAQ)

**Q: 首次启动后封面没有立刻全出来？**  
A: NasStream 采用后台限流预热（默认最多 2 路并发 `ffmpeg` 防止占满低功耗 NAS CPU），页面滚动到的视频会按需实时生成封面并永久缓存到 `data/cache/thumbs/`，第二次打开即可秒出。

**Q: 为什么删除按钮在某些视频上不显示，或接口返回 403？**  
A: 该视频所在的媒体库在 `config.yaml` 中配置了 `readonly: true`。只读库会彻底禁止手动与自动删除，保障珍贵资料安全。

**Q: 如何在飞牛 fnOS / 群晖 / Unraid 上配置 HTTPS 公网访问和独立分享域名？**  
A: 请参阅 [DEPLOY.md](DEPLOY.md)，内含完整的 Caddy / Nginx 反向代理模板与双域名隔离方案。

---

## 开源协议

基于 [MIT License](LICENSE) 开源。
