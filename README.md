# <img src="./static/xiaomi-album-syncer-logo.png" alt="logo" width="22"> Xiaomi Album Syncer

全量 / 增量 / 定时 / 云端事件触发，把**小米云服务**与 **Apple iCloud** 中的照片、视频和录音同步到本地存储或 NAS。

[![Website](https://img.shields.io/badge/Docs-xas.coooolfan.com-0f172a?style=flat)](https://xas.coooolfan.com/zh-CN/docs/)
[![GitHub Stars](https://img.shields.io/github/stars/Coooolfan/XiaomiAlbumSyncer?style=flat)](https://github.com/Coooolfan/XiaomiAlbumSyncer/stargazers)
[![Docker Pulls](https://img.shields.io/docker/pulls/coolfan1024/xiaomi-album-syncer?style=flat)](https://hub.docker.com/r/coolfan1024/xiaomi-album-syncer)
[![QQ Group](https://img.shields.io/badge/QQ%20%E7%BE%A4-1059332701-12B7F5?style=flat)](https://qm.qq.com/q/H2trW6JWM4)

![banner](./static/banner.avif)

> 完整使用文档请访问 **[xas.coooolfan.com](https://xas.coooolfan.com/zh-CN/docs/)**。提交 Issue 后记得常回来看看回复，或加入 **[QQ 群：1059332701](https://qm.qq.com/q/H2trW6JWM4)** 交流。

<a href="https://trendshift.io/repositories/16552?utm_source=trendshift-badge&amp;utm_medium=badge&amp;utm_campaign=badge-trendshift-16552" target="_blank" rel="noopener noreferrer"><img src="https://trendshift.io/api/badge/trendshift/repositories/16552/daily?language=Kotlin" alt="Coooolfan%2FXiaomiAlbumSyncer | Trendshift" width="250" height="55"/></a>

## 核心特性

- **多云服务与多账号**：统一管理多个小米账号（扫码登录、自动续期）与 [Apple iCloud](https://xas.coooolfan.com/zh-CN/docs/icloud/) 账号（支持 2FA）。
- **灵活的同步策略**：支持位点增量、时间线比对与全量刷新；支持定时任务（Cron）以及小米云普通相册的**云端事件触发**。
- **原件与完整媒体类型**：支持照片/视频原件、Apple **Live Photo**（图片 + 配套 `.mov`）以及小米云录音备份。
- **元数据与归档**：支持自定义[下载路径表达式](https://xas.coooolfan.com/zh-CN/docs/expression-target-path/)，并自动回填 [EXIF 拍摄时间与文件系统时间](https://xas.coooolfan.com/zh-CN/docs/exif/)。
- **安全与控制台访问**：提供简洁 Web UI，支持密码、[Passkey](https://xas.coooolfan.com/zh-CN/docs/passkey/)、[OIDC 单点登录](https://xas.coooolfan.com/zh-CN/docs/oidc/)与[原生 HTTPS](https://xas.coooolfan.com/zh-CN/docs/ssl/)。
- **通知与自动化**：支持自定义 [Webhook 消息通知](https://xas.coooolfan.com/zh-CN/docs/notification/)，内置 [MCP Server](https://xas.coooolfan.com/zh-CN/docs/mcp/) 接入 AI 助手。

## 快速开始

### Docker

```bash
docker run -d \
  -p 8232:8080 \
  --name xiaomi-album-syncer \
  -v ~/xiaomi-album-syncer/download:/app/download \
  -v ~/xiaomi-album-syncer/db:/app/db \
  coolfan1024/xiaomi-album-syncer:latest
```

需要更低内存占用可使用 Native 镜像：`coolfan1024/xiaomi-album-syncer:latest-native`（JVM 与 Native 镜像数据库完全互通）。

### Docker Compose

```bash
mkdir -p ~/xiaomi-album-syncer && cd ~/xiaomi-album-syncer
curl -O https://raw.githubusercontent.com/Coooolfan/XiaomiAlbumSyncer/main/docker/docker-compose.yml
docker compose up -d
```

启动后访问 `http://localhost:8232` 完成管理员密码初始化、绑定云账号并创建同步任务。详细步骤请参阅 [快速开始文档](https://xas.coooolfan.com/zh-CN/docs/quick-start/)。

> [!NOTE]
> 跨多个版本升级前建议先浏览 [Releases](https://github.com/Coooolfan/XiaomiAlbumSyncer/releases) 说明，不建议使用自动更新工具无人值守升级。

## 文档导航

| 主题 | 文档链接 |
| --- | --- |
| 快速开始 | [xas.coooolfan.com/zh-CN/docs/quick-start](https://xas.coooolfan.com/zh-CN/docs/quick-start/) |
| 原生安装（二进制 / JVM） | [xas.coooolfan.com/zh-CN/docs/native-install](https://xas.coooolfan.com/zh-CN/docs/native-install/) |
| EXIF 与文件时间 | [xas.coooolfan.com/zh-CN/docs/exif](https://xas.coooolfan.com/zh-CN/docs/exif/) |
| iCloud 照片同步 | [xas.coooolfan.com/zh-CN/docs/icloud](https://xas.coooolfan.com/zh-CN/docs/icloud/) |
| 下载路径表达式 | [xas.coooolfan.com/zh-CN/docs/expression-target-path](https://xas.coooolfan.com/zh-CN/docs/expression-target-path/) |
| SSL / Passkey / OIDC | [SSL](https://xas.coooolfan.com/zh-CN/docs/ssl/) · [Passkey](https://xas.coooolfan.com/zh-CN/docs/passkey/) · [OIDC](https://xas.coooolfan.com/zh-CN/docs/oidc/) |
| 通知与 MCP | [消息通知](https://xas.coooolfan.com/zh-CN/docs/notification/) · [MCP 服务](https://xas.coooolfan.com/zh-CN/docs/mcp/) |
| 常见问题（含 v2 迁移与反向代理） | [xas.coooolfan.com/zh-CN/docs/faq](https://xas.coooolfan.com/zh-CN/docs/faq/) |

## 致谢

- [LINUX DO](https://linux.do)
- [icloudpd](https://github.com/icloud-photos-downloader/icloud_photos_downloader)
- [kei](https://github.com/rhoopr/kei)

感谢社区中的各类开源项目与参与反馈的用户。

## Star History

<picture>
  <source
    media="(prefers-color-scheme: dark)"
    srcset="
      https://api.star-history.com/svg?repos=Coooolfan/XiaomiAlbumSyncer&type=Date&theme=dark
    "
  />
  <source
    media="(prefers-color-scheme: light)"
    srcset="
      https://api.star-history.com/svg?repos=Coooolfan/XiaomiAlbumSyncer&type=Date
    "
  />
  <img
    alt="Star History Chart"
    src="https://api.star-history.com/svg?repos=Coooolfan/XiaomiAlbumSyncer&type=Date"
  />
</picture>
