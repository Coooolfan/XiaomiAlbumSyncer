# NAS 平台分发方案：飞牛 fnOS（FPK）与 ZimaOS

本文档定义 Xiaomi Album Syncer 面向 **飞牛 fnOS** 与 **ZimaOS** 的打包契约、存储与权限模型、CI 发布流程及运维约束。所有兼容性结论均基于 2026-12-26 在 AMD64 环境（`0.23.0`，仓库提交 `f68d3d3`）的实机验证。

---

## 一、平台方案总览

| 维度 | 飞牛 fnOS | ZimaOS |
|---|---|---|
| 分发格式 | **Native FPK**（`.fpk`） | **Docker Compose**（含 `x-casaos` 元数据） / AppStore 源 |
| 运行载体 | GraalVM Linux 原生二进制 + 随包 ExifTool | Docker 镜像 `coolfan1024/xiaomi-album-syncer:<version>-native` |
| 运行身份 | 飞牛专用包用户（`run-as: package`，非 root） | 镜像默认用户（root，无特权模式、无 Docker socket） |
| 数据库与日志 | `/vol{n}/@appdata/xas/{db,logs}`（`$TRIM_PKGVAR`） | `/DATA/AppData/xas/{db,logs}` → `/app/{db,logs}` |
| 照片下载路径 | 用户在 XAS 中直接填写已授权的完整宿主机路径（如 `/vol1/1000/Photos/Xiaomi`），**无容器路径映射** | 宿主机 `/DATA/Downloads/XAS` → 容器内 `/app/download` |
| 系统自带相册联动 | ✅ 飞牛相册直接索引用户授权目录 | ✅ ZimaOS Photos 直接索引 `Downloads/XAS` |
| 第三方图库（Immich） | ✅ Docker 图形界面直接勾选同一用户目录只读挂载 | ✅ 直接将 `/DATA/Downloads/XAS` 只读挂载至 `/external/xas:ro` |
| 默认端口 | `8232`（由 `manifest.service_port` 声明） | `8232 -> 8080` |
| 安装包体积（AMD64） | 约 49 MB（含 106 MB 原生二进制 + 21 MB ExifTool） | 仅 YAML 描述（运行时拉取 Docker 镜像） |

---

## 二、飞牛 fnOS（Native FPK）

### 2.1 运行时兼容性契约

飞牛 fnOS 1.2.1202（AMD64）底层为 Debian 12 (bookworm)，内核 `6.18.18.c1274-trim`。宿主机原生具备全部运行条件，无需安装 Docker 或 JVM：

- **C 运行库**：系统为 `GLIBC 2.36` 且自带 `/lib/x86_64-linux-gnu/libz.so.1`。现有 `ubuntu-24.04` 构建的 0.23.0 GraalVM 原生二进制（含内嵌 `libsqlitejdbc.so`）`.dynstr` 最高仅依赖 `GLIBC_2.34`，无需重新编译即可直接运行。
- **Perl 环境**：系统预装完整 `perl 5.36.0` 与 `perl-modules-5.36`（包含 `Compress::Zlib`、`Digest::MD5`、`Encode`、`Time::Local`、`File::Basename`）。
- **TLS 证书**：系统自带 `/etc/ssl/certs/ca-certificates.crt`，专用包用户可读；实测原生进程直连 `https://account.xiaomi.com` TLS 握手正常。
- **ExifTool 策略**：飞牛系统自带的 `/usr/local/bin/exiftool` 版本偏旧（`12.92`）。FPK 随包内置固定版本 ExifTool（纯 Perl 脚本，无架构差异，建议锁定 `13.71` 及以上以包含 `CVE-2026-151084` 修复），启动时将 `${TRIM_APPDEST}/exiftool` 置入 `PATH` 首位，XAS 默认 `exifToolPath = "exiftool"` 开箱即用。

### 2.2 FPK 目录布局与核心配置

```text
xas/
├── manifest
├── ICON.PNG
├── ICON_256.PNG
├── config/
│   ├── privilege
│   └── resource
├── cmd/
│   ├── main
│   ├── install_init / install_callback
│   ├── upgrade_init / upgrade_callback
│   ├── uninstall_init / uninstall_callback
│   └── config_init / config_callback
├── wizard/
└── app/
    ├── server/xiaomi-album-syncer     # GraalVM Linux 原生二进制（chmod 755）
    ├── exiftool/                      # 锁定版本 ExifTool（含 exiftool 与 lib/）
    └── ui/
        ├── config
        └── images/
```

**`manifest`**

```ini
appname = xas
version = 0.23.0
display_name = Xiaomi Album Syncer
desc = 将小米云和 iCloud 相册同步到 NAS。首次打开请立即设置管理密码。
platform = x86
source = thirdparty
maintainer = Coooolfan
distributor = Coooolfan
desktop_uidir = ui
desktop_applaunchname = xas.Application
service_port = 8232
checkport = true
ctl_stop = true
os_min_version = 1.2.1200
```

**`config/privilege`**（禁止使用 `root` 运行长期服务）

```json
{
  "defaults": {
    "run-as": "package"
  },
  "username": "xas",
  "groupname": "xas"
}
```

**`config/resource`**（保留默认应用共享目录用于开箱试用）

```json
{
  "data-share": {
    "shares": [
      { "name": "xas" },
      { "name": "xas/data" }
    ]
  }
}
```

**`app/ui/config`**

```json
{
  ".url": {
    "xas.Application": {
      "title": "Xiaomi Album Syncer",
      "icon": "images/icon_{0}.png",
      "type": "url",
      "protocol": "http",
      "port": "8232",
      "url": "/",
      "allUsers": false
    }
  }
}
```

**`cmd/main` 关键契约**

- 启动前创建 `${TRIM_PKGVAR}/db` 与 `${TRIM_PKGVAR}/logs`，切换工作目录至 `${TRIM_PKGVAR}`（对应 `/vol{n}/@appdata/xas`）。
- 注入环境变量：
  - `PATH="${TRIM_APPDEST}/exiftool:${PATH}"`
  - `SERVER_PORT="${TRIM_SERVICE_PORT:-8232}"`
  - `APP_DB_PATH="${TRIM_PKGVAR}/db/xiaomialbumsyncer.db"`
  - `TMPDIR="${TRIM_PKGTMP}"`（将临时文件落在存储空间 `/vol{n}/@apptemp/xas`，避免大文件占满系统盘 `/`）
- 使用子 shell `exec "${TRIM_APPDEST}/server/xiaomi-album-syncer" >> "${TRIM_PKGVAR}/info.log" 2>&1 &` 直接记录应用进程自身 PID（避免记录外层 `bash` 导致 `SIGTERM` 无法送达）。
- 启动后做短时存活检查，异常退出时将最近错误日志写入 `${TRIM_TEMP_LOGFILE}` 并返回非零状态码。
- `stop` 发送 `SIGTERM` 并最多等待 15 秒，确保 Solon HTTP、`JobManager` 与 SQLite 连接池优雅退出并完成 WAL checkpoint；超时后再 `SIGKILL`。

### 2.3 存储隔离与目录授权模型

- **私有数据隔离**：SQLite 数据库与日志存于 `/vol{n}/@appdata/xas/`，与程序目录 `/vol{n}/@appcenter/xas/` 分离，不会暴露在「我的文件」或「应用文件」中，也不会被飞牛相册误扫描。
- **用户目录直写（零重启生效）**：
  - 飞牛相册和 Docker 图形路径选择器均不包含「应用文件」，仅能选择「我的文件 / 外接存储 / 他人共享 / 远程挂载」等目录。
  - Native FPK 直接运行在宿主机，用户在飞牛「系统设置 → 应用 → Xiaomi Album Syncer → 可访问文件 → 添加」授予任意目录的读写权限后，内核态 Windows ACL 立即生效，**无需重启应用、无需维护任何路径映射**，在 XAS 中直接填写 `/` 开头的完整宿主机路径（如 `/vol1/1000/Photos/Xiaomi`）即可读写；移除授权后同样无需重启即刻恢复 `Permission denied`。
  - 重启应用后，飞牛会将已授权路径以 `:` 分隔自动注入环境变量 `TRIM_DATA_ACCESSIBLE_PATHS`。

### 2.4 飞牛 `trimacl` 与 ExifTool 打包期 Patch（必做）

飞牛数据卷挂载参数为 `ext4 (rw,relatime,trimacl,prjquota)`，Windows ACL 存储在 inode 的 `system.trim_acl` 扩展属性中。上游 ExifTool（截至 `13.71`）在 `lib/Image/ExifTool/Writer.pl` 复制文件属性时无条件执行：

```perl
if (defined $mode and not defined $self->GetNewValue('FilePermissions')) {
    eval { chmod($mode & 07777, $dst) };
}
```

在飞牛 `trimacl` 上，显式调用 `chmod` 会导致内核为文件写入独立的 `system.trim_acl`：
- 当文件对外呈 `0000` 权限位时，`chmod(0000)` 直接将刚写完 EXIF 的照片锁死，包用户自身立刻 `Permission denied`；
- 即使文件对外呈 `700`（如整机重启后），`chmod(0700)` 仍会写入独立 `system.trim_acl`、打断父目录 ACL 继承，导致后续新增的目录共享权限无法覆盖旧照片。

**解决方式**：在 FPK 打包脚本中锁定 ExifTool 版本号与 SHA-256，解压后对 `lib/Image/ExifTool/Writer.pl` 做严格断言的 1 行替换（匹配数量不等于 1 时直接中止构建，防止未来升级版本静默失效）：

```python
from pathlib import Path

writer = Path("app/exiftool/lib/Image/ExifTool/Writer.pl")
src = writer.read_text()
old = (
    "    if (defined $mode and not defined $self->GetNewValue('FilePermissions')) {\n"
    "        eval { chmod($mode & 07777, $dst) };\n"
    "    }"
)
new = (
    "    # Patched for fnOS trimacl: skip chmod to preserve parent Windows ACL inheritance\n"
    "    if (0 && defined $mode and not defined $self->GetNewValue('FilePermissions')) {\n"
    "        eval { chmod($mode & 07777, $dst) };\n"
    "    }"
)
assert src.count(old) == 1, "ExifTool Writer.pl chmod block changed; review patch"
writer.write_text(src.replace(old, new, 1))
```

实测打补丁后原地执行 `exiftool -overwrite_original` 时，`getfattr` 不产生独立 `system.trim_acl`，完整保持父目录动态 ACL 继承，包用户与目录所有者均正常读写且飞牛相册自动索引。

### 2.5 飞牛最终用户使用流程

1. 在飞牛应用中心安装 `Xiaomi Album Syncer`。
2. 在飞牛「文件管理 → 我的文件」创建或选定存放目录（如 `Photos/Xiaomi`），右键「复制原始路径」拿到完整路径（如 `/vol1/1000/Photos/Xiaomi`）。
3. 打开飞牛「应用设置 → 可访问文件 → 添加」，勾选该目录并授予**读写**权限。
4. 打开 XAS，初始化管理密码、绑定云账号，新建同步任务并将下载目录设为 `/vol1/1000/Photos/Xiaomi`。
5. **相册 / Immich 消费**：
   - **飞牛相册**：在「文件夹管理」勾选 `我的文件/Photos/Xiaomi`（位于默认 `Photos` 下时已自动在索引范围内），同步照片自动入库。
   - **Immich**：在飞牛 Docker 图形界面直接勾选该目录，只读挂载到 `/external/xas:ro`（Immich 容器需以具备对应 ACL 权限的身份运行，如默认 root 或目录所有者 UID；未授权的非特权 UID 65534 会被 `trimacl` 拒绝）。

### 2.6 仓库侧配套增强建议

- **默认下载路径动态化（P1）**：`web/src/utils/crontabForm.ts` 当前硬编码默认路径 `/app/download`（在飞牛宿主机上不存在）。建议新增后端下发默认路径（按优先级：`TRIM_DATA_ACCESSIBLE_PATHS` 首个路径 → `TRIM_DATA_SHARE_PATHS` 中 `*/data` → `/app/download`），避免飞牛新用户直接沿用默认值报错。
- **飞牛目录选择器集成（可选，P2）**：接入飞牛 Open API JS SDK 的 `pickSharedFile` 与后端 `trim.file.getSharedAccessibleFolders`，可在 XAS 任务表单内一键弹窗选目录并自动完成「可访问文件」授权和路径回填。

---

## 三、ZimaOS（Docker Compose）

### 3.1 Compose 与存储契约

ZimaOS 复用现有 `coolfan1024/xiaomi-album-syncer:<version>-native` 镜像，容器工作目录为 `/app`，默认下载路径 `/app/download` 与相对路径 `./download` 自然指向同一目录。

```yaml
name: xas
services:
  xas:
    image: coolfan1024/xiaomi-album-syncer:0.23.0-native
    platform: linux/amd64
    container_name: xas
    restart: unless-stopped
    ports:
      - target: 8080
        published: "8232"
        protocol: tcp
    volumes:
      - type: bind
        source: /DATA/AppData/xas/db
        target: /app/db
      - type: bind
        source: /DATA/AppData/xas/logs
        target: /app/logs
      - type: bind
        source: /DATA/Downloads/XAS
        target: /app/download
    x-casaos:
      ports:
        - container: "8080"
          description: { en_US: Web UI, zh_CN: 管理页面 }
      volumes:
        - container: /app/db
          description: { en_US: Private database, zh_CN: 私有数据库 }
        - container: /app/logs
          description: { en_US: Logs, zh_CN: 日志 }
        - container: /app/download
          description: { en_US: Photos, zh_CN: 相册下载目录 }
x-casaos:
  id: com.coooolfan.xas
  architectures: [amd64]
  author: Coooolfan
  developer: Coooolfan
  category: Backup
  main: xas
  port_map: "8232"
  scheme: http
  icon: https://raw.githubusercontent.com/Coooolfan/XiaomiAlbumSyncer/0.23.0/static/xiaomi-album-syncer-logo.png
  title: { en_US: Xiaomi Album Syncer, zh_CN: Xiaomi Album Syncer }
  tagline: { en_US: Back up cloud photos, zh_CN: 云相册备份 }
  description: { en_US: Sync Xiaomi Cloud and iCloud photos to local storage., zh_CN: 将小米云和 iCloud 照片同步到本地。 }
  version: "0.23.0"
  repo: https://github.com/Coooolfan/XiaomiAlbumSyncer
```

### 3.2 跨应用共享与部署约束

- **ZimaOS Files / Photos**：容器内写入 `/app/download` 的照片文件权限为 `0644`，非 root UID（如 `65534`）可直接读取；ZimaOS Files 可直接预览，ZimaOS Photos 将 `Downloads/XAS` 添加为来源后自动索引分辨率、拍摄时间与完整路径。
- **Immich 外部图库**：仅将 `/DATA/Downloads/XAS` 只读挂载至 Immich 容器 `/external/xas:ro`，切勿暴露 `/DATA/AppData/xas/db` 或 `logs`。
- **数据盘容量**：ZimaOS 默认 `/DATA/Downloads/XAS` 位于系统盘时仅适合小规模测试，批量同步前应在 Compose 中将 `source` 调整到独立数据盘并保持容器内 `target: /app/download` 不变。
- **初始化安全**：部署后先完成 XAS 密码初始化，再向局域网其他成员开放访问。

### 3.3 分发渠道

1. **GitHub Release 直发**：随每个稳定版本 Release 上传 `docker-compose.yml`，用户在 ZimaOS 桌面「应用 → 安装自定义应用 → 导入 YAML」即可安装。
2. **自建 AppStore 源（可选）**：使用 [IceWhaleTech/build-appstore-action](https://github.com/IceWhaleTech/build-appstore-action) 构建包含 `store-config.json`、`supported-languages.json` 与 `Apps/XAS/docker-compose.yml` 的目录，部署至独立静态站点（避免覆盖现有官网 Pages）。
3. **官方源上架（可选）**：按 [IceWhaleTech/CasaOS-AppStore](https://github.com/IceWhaleTech/CasaOS-AppStore/blob/main/CONTRIBUTING.md) 规范提交 PR；无需每个补丁版本都提交官方源。

---

## 四、CI 打包与发布流程

### 4.1 接入 `.github/workflows/cd.yml`

`cd.yml` 中的 `build-assets` 已调用 `build.yml` 产出 Linux 原生二进制与 `-native` Docker 镜像。建议在同一次发布流水线中新增 `build-nas-packages` job：

- **依赖关系**：`needs: [prepare-release, build-assets, create-draft-release]`，仅对稳定三段版本号（`X.Y.Z`，跳过预发布）执行。
- **飞牛 Native FPK 构建**：
  1. 下载 `build-assets` 产出的 `xiaomi-album-syncer-linux-x64`（后续扩展 `arm64` 时按架构分别打 `platform = x86` 与 `platform = arm` 包，不混打 `all`）；
  2. 下载锁定版本与 SHA-256 的 ExifTool，并执行 2.4 节的 `Writer.pl` 严格断言 patch；
  3. 同步版本号至 `manifest`；
  4. 使用锁定版本的 `fnpack` 构建：配置 `FN_KEY` / `FN_CERT`（通过受保护的 GitHub Environment Secrets 提供，绝不入库或暴露给 PR）生成 `xas-<version>-x86-signed.fpk`；正式发版必须断言已签名产物存在，禁止上传 `--nosign` 调试包。
- **ZimaOS Compose 构建与校验**：
  1. 替换版本号并执行 `docker compose config --format json` 校验语法；
  2. 脚本校验挂载契约：必须存在可写的 `/app/download` 绑定挂载，且照片目录与私有数据目录（`/app/db`、`/app/logs`）不得互相嵌套重叠。
- **发布衔接**：将签名 FPK、ZimaOS `docker-compose.yml` 与校验和上传至草稿 Release；`publish-release` 同时依赖 `build-nas-packages` 与 `upload-release-assets`。飞牛官方应用商店与 ZimaOS 官方源的提审独立于核心 Release，避免外部审核阻塞发版。

### 4.2 升级、卸载与回滚规范

- **飞牛就地覆盖升级**：在飞牛应用中心 Web UI「手动安装」上传更高版本 `.fpk` 会自动进入「更新中」流程，先停止旧进程、替换 `@appcenter` 程序文件、再拉起新进程；实测 `/vol{n}/@appdata/xas/db` 与「可访问文件」授权均完整保留。（注意：`appcenter-cli install-fpk` 对已安装应用不会执行覆盖升级。）
- **飞牛卸载行为**：飞牛卸载确认弹窗不删除共享数据与应用数据目录（`/vol{n}/@appdata/xas` 与 `/var/apps/xas/shares/xas/data` 均保留）。
- **生产升级与回滚铁律**：
  1. 跨版本升级前先在应用中心 / ZimaOS 桌面停止应用，备份数据库文件（确认 `-wal/-shm` 已收敛或一并备份）；
  2. 涉及数据库 Flyway 迁移的回滚，必须同时恢复旧版安装包/镜像与对应的停机数据库备份；
  3. 严禁通过清空下载目录或清空数据卷的方式回滚。

---

## 五、实机核验基线（2026-12-26）

测试环境：GCE `asia-east2-a` 嵌套虚拟化 KVM，客户机分别为 **fnOS 1.2.1202** 与 **ZimaOS 1.8.1**（均为 AMD64），基线版本为 `0.23.0`。

### 已完成验证

- **飞牛 Native FPK**：`GLIBC_2.34` 兼容 Debian 12（`GLIBC 2.36`）；应用中心安装 8 秒就绪，冷启动 256 ms，`nativeImage: true`，SQLite 3.55 + 18 项 Flyway 迁移通过；包用户隔离运行（UID 994 / GID 989，RSS ~131 MB）；随包 ExifTool 13.68 正常；出站直连 `https://account.xiaomi.com` TLS 握手返回 HTTP 200；「可访问文件」添加/移除权限均零重启立即生效；`Writer.pl` 1 行 patch 后原地 `exiftool -overwrite_original` 保持 `trimacl` 父目录继承且飞牛相册自动索引（320×240 缩略图 / 640×480 原图）；`SIGTERM` 1 秒内优雅停机收敛 WAL；Web UI 手动安装 `0.23.0 -> 0.23.1` 覆盖升级保留数据库与目录授权；整机重启 26 秒内应用中心自动拉起。
- **ZimaOS Docker Compose**：通过 YAML 导入安装与启停正常；`/DATA/AppData/xas/{db,logs}` 与 `/DATA/Downloads/XAS` 挂载正常；ZimaOS Files 预览与 ZimaOS Photos 索引通过；非 root UID 65534 读取校验一致。

### 尚未验证项（正式上架前需补齐）

- [ ] ARM64 架构飞牛与 ZimaOS 实机构建及安装验证
- [ ] 真实小米云 / iCloud 账号下载、大视频 ExifTool 改写与增量同步回归
- [ ] 飞牛官方开发者证书签名（`fnpack build --key --cert`）与商店提审
- [ ] 真实 Immich 实例挂载飞牛用户目录 / ZimaOS 目录的扫描与新增文件监听
- [ ] ZimaOS 自建在线 AppStore 源的客户端订阅与更新推送
