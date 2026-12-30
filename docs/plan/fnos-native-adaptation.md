# 飞牛 fnOS 原生深度适配方案

本文档定义 Xiaomi Album Syncer（包名 `com.coooolfan.xas`）在飞牛 fnOS 平台上的原生深度适配架构与边界，涵盖**通用网络传输与子路径支持**、**可扩展宿主机平台抽象**、**飞牛统一网关与托管鉴权**、**快捷/表达式双模式目录授权**，以及**低侵入原生体验融合**。

---

## 一、核心原则与环境变量契约

### 1.1 架构原则
- **默认无感隔离**：所有平台原生特性均通过运行期环境变量按需激活；未配置时默认为 `APP_PLATFORM=standalone`，Docker、独立二进制与本地开发行为与现有版本 100% 一致，不初始化任何宿主 SDK、不请求平台接口、不渲染任何平台专属 UI。
- **能力正交与多平台可扩展**：
  - 与平台无关的传输/路由能力（子路径前缀、Unix Domain Socket 监听）设计为通用环境变量，所有部署形态及未来其他 NAS 平台均可复用；
  - 原生宿主机适配由单一通用枚举环境变量 `APP_PLATFORM` 驱动，当前支持 `standalone`（默认）与 `fnos`，后续扩展绿联、群晖、ZimaOS 等平台时仅需新增枚举值及对应适配器。
- **单一构建产物**：同一份前后端构建产物同时兼容 `/`、任意反代子路径以及飞牛统一网关 `/app/com-coooolfan-xas`，不引入双套构建流水线。

### 1.2 平台版本基线
- **fnOS 系统版本**：`os_min_version = 1.2.1200`（覆盖统一网关 `1.1.31+`、开放 API 与 JS SDK `1.2.0401+`、`TRIM_SYS_TIMEZONE` `1.2.1200+`）。
- **飞牛手机 App**：开放 API 要求 `1.34.0+`，`feature.app` 容器样式在 `1.36.0+` 生效（低版本与桌面端自动忽略）。
- **运行时环境**：JDK 25 / GraalVM 25 Native Image，不新增第三方网络框架依赖。

### 1.3 环境变量命名契约

#### 应用与服务端通用环境变量（与 `app.yml` 现有 `APP_DB_PATH` / `SERVER_PORT` 风格对齐）

| 环境变量 | 默认值 | 说明 |
|---|---|---|
| `APP_PLATFORM` | `standalone` | 宿主平台枚举：`standalone`（默认，常规部署）或 `fnos`（飞牛原生模式）；预留给后续其他 NAS 平台原生适配扩展。后端同步将该枚举下发给前端（如 `platform: "standalone" \| "fnos"`） |
| `SERVER_CONTEXT_PATH` | 空（根路径 `/`） | 应用对外暴露的子路径前缀（如 `/xas`、`/app/com-coooolfan-xas`）。后端前置 Filter 自动剥离该前缀并处理无尾斜杠重定向；普通 Docker / Nginx 子路径反代亦可直接使用 |
| `SERVER_UNIX_SOCKET` | 空（禁用） | 通用 Unix Domain Socket 监听路径（如 `${TRIM_APPDEST}/app.sock`）。非空时启动内嵌 UDS 桥接器监听该 socket，并将内部 HTTP 监听收口至 `127.0.0.1` 随机端口 |

#### 飞牛系统自动注入变量（只读，由 fnOS 在调用 `cmd/main` 时注入，子进程自动继承）
官方契约见 [飞牛环境变量文档](https://developer.fnnas.com/docs/core-concepts/environment-variables/) 与 [开放 API 调用方式](https://developer.fnnas.com/api/calling/)：

| 环境变量 | 说明 |
|---|---|
| `TRIM_APPDEST` | 应用安装后的程序目录（`target` 目录，如 `/var/apps/com.coooolfan.xas/target`），统一网关 socket 位于 `${TRIM_APPDEST}/app.sock` |
| `TRIM_APPNAME` | 应用包名（`com.coooolfan.xas`），调用飞牛开放 API 时作为 `appName` |
| `TRIM_API_TOKEN` | 后端调开放 API 的 Bearer Token，每次调用从进程环境变量实时读取，禁止持久化或下发前端 |
| `TRIM_DATA_ACCESSIBLE_PATHS` | 系统注入的已授权路径列表（`:` 分隔） |
| `TRIM_SYS_TIMEZONE` | 系统时区（如 `Asia/Shanghai`），由 `cmd/main` 导出为标准 `TZ` 环境变量 |

---

## 二、通用能力：子路径前缀与 Unix Domain Socket 桥接

### 2.1 子路径前缀支持（`SERVER_CONTEXT_PATH`）

#### 后端前置 Filter
在 `SaTokenInterceptor` 与静态资源处理之前注册高优先级 `Filter`（仅在 `SERVER_CONTEXT_PATH` 非空时生效，标准化为以 `/` 开头且无尾斜杠，如 `/app/com-coooolfan-xas`）：
- 精确命中 `${contextPath}`（无尾斜杠）时，返回 `302` 重定向至 `${contextPath}/`，确保浏览器正确解析相对路径资源。
- 命中 `${contextPath}/...` 时，调用 Solon 原生 `ctx.pathNew(...)` 剥离前缀，使现有 Controller（`/api/...`）、`IndexMapping` 与静态资源零改动生效。
- 启用 `SERVER_CONTEXT_PATH` 时，Sa-Token Cookie 路径收窄为 `${contextPath}/`，避免同域多应用冲突。

#### 前端相对资源与动态 API 基址
前端路由已采用 `createWebHashHistory`，仅需 4 处通用改动即可同时兼容 `/` 与任意子路径：
1. `web/vite.config.ts`：设置 `base: './'`。
2. `web/index.html` 与 `web/src/layout/DashboardLayout.vue`：`/logo.avif` 改为 `./logo.avif`。
3. `web/src/ApiInstance.ts`：将静态 `BASE_URL = ''` 改为动态读取 `window.location.pathname.replace(/\/+$/, '')`；401 跳转目标改为 `${BASE_URL}/`。
4. `web/src/layout/DashboardLayout.vue`：登出跳转（`standalone` 模式保留）改为 `${BASE_URL}/`。

### 2.2 通用内嵌 UDS 桥接器（`SERVER_UNIX_SOCKET`）

Solon 内置的 `smart-http` 基于 Java AIO，不支持直接监听 Unix Domain Socket。当 `SERVER_UNIX_SOCKET` 非空时：

1. **内部监听收口**：Solon 仅绑定 `127.0.0.1` 的系统分配随机端口（不对外暴露任何网卡端口）。
2. **JDK 25 原生 UDS 桥接**：使用 `ServerSocketChannel.open(StandardProtocolFamily.UNIX)` 监听 `SERVER_UNIX_SOCKET`（启动前清理残留 socket 文件，退出时删除），通过 Virtual Threads 将每个连接双向字节流透传至 `127.0.0.1:<internalPort>`。不解析 HTTP 报文，天然兼容 Keep-Alive、SSE、WebSocket 与大文件流，且在 GraalVM 25 Native Image 下零额外依赖。
3. **可信来源判定（Loopback 源端口白名单）**：
   - 桥接器向 `127.0.0.1:<internalPort>` 建连前先 `bind(InetSocketAddress("127.0.0.1", 0))`，将分配到的本地临时源端口登记至进程内 `ConcurrentHashMap<Int, Boolean>`，连接关闭时移除。
   - 业务鉴权层可通过 `isFromUnixSocket(ctx)`（判定 `ctx.remoteIp() == "127.0.0.1"` 且 `ctx.remotePort()` 命中白名单）精确识别是否来自 UDS 网关，彻底防止本机其他进程直连内部端口伪造网关注入的 Header。

---

## 三、飞牛核心能力一：统一网关与免二次登录（`APP_PLATFORM=fnos`）

### 3.1 FPK 清单、启动脚本与入口配置

契约参考：[统一网关](https://developer.fnnas.com/docs/core-concepts/gateway-registration/)、[Manifest](https://developer.fnnas.com/docs/core-concepts/manifest/)、[应用入口（含 `feature.app`）](https://developer.fnnas.com/docs/core-concepts/app-entry/)、[开放 API 调用方式（`micro_app`）](https://developer.fnnas.com/api/calling/)。

按飞牛统一网关规范，`gatewayPrefix` 对应 `/app/{appname}` 且禁止包含 `.`（替换为 `-`），本应用固定为 `/app/com-coooolfan-xas`。

- **`pkg/fnos/template/manifest.template`**
  - 移除 `service_port = 8232`，设置 `checkport = false`（不再对外监听独立 TCP 端口）。
  - 新增 `micro_app = true`（启用飞牛微应用宿主环境，使 `@trimjs/web-app` 正常初始化）。
- **`pkg/fnos/template/cmd/main`**
  - 导出通用三变量与系统时区：
    ```bash
    export APP_PLATFORM="fnos"
    export SERVER_CONTEXT_PATH="/app/com-coooolfan-xas"
    export SERVER_UNIX_SOCKET="${TRIM_APPDEST}/app.sock"
    if [ -n "${TRIM_SYS_TIMEZONE:-}" ]; then
        export TZ="${TRIM_SYS_TIMEZONE}"
    fi
    ```
- **`pkg/fnos/template/app/ui/config`**
  - 切换为统一网关 + `iframe` 桌面窗口入口，仅管理员可见（`allUsers: false`），并配置飞牛 App 容器样式：

```json
{
  ".url": {
    "com.coooolfan.xas.Application": {
      "title": "Xiaomi Album Syncer",
      "icon": "images/icon_{0}.png",
      "type": "iframe",
      "protocol": "",
      "gatewayPrefix": "/app/com-coooolfan-xas",
      "gatewaySocket": "app.sock",
      "url": "/app/com-coooolfan-xas",
      "allUsers": false,
      "feature": {
        "app": {
          "navigationStyle": "default",
          "navigationBarTextStyle": "auto",
          "navigationBarBackgroundColor": "auto",
          "backgroundColor": "auto",
          "desktopMode": "auto",
          "hideCopyLink": true
        }
      }
    }
  }
}
```

### 3.2 飞牛托管鉴权与禁用本地认证体系

当 `APP_PLATFORM=fnos` 时，应用完全由飞牛统一网关托管身份（网关注入 `X-Trim-Userid`、`X-Trim-Isadmin`、`X-Trim-Username`，见 [统一网关文档](https://developer.fnnas.com/docs/core-concepts/gateway-registration/)），FPK 内不再支持 password、Passkey 与 OIDC：

- **后端行为**
  - **严格网关门禁**：要求请求来自 UDS 白名单（`isFromUnixSocket(ctx)`）且飞牛网关注入的 `X-Trim-Isadmin` 为 `"true"`（忽略大小写）；非白名单或非管理员请求直接返回 `403`。
  - **自动初始化与免登会话**：
    - 启动时（或首次请求前）确保数据库存在默认 `SystemConfig` 记录，跳过首次设置密码流程。
    - 放行通过门禁的请求并自动建立管理员会话（`StpUtil.login(0)`），所有带 `@SaCheckLogin` 的现有 Controller 零改动生效。
  - **禁用本地认证端点**：拒绝密码初始化/登录/修改、Passkey 注册与登录、OIDC 配置与回调、`/api/token` 登出接口（统一返回 `403`）。
  - **向前端下发平台枚举**：在公开接口 `GET /api/auth/methods`（`AuthMethodsResponse`）及 `GET /api/system-config/info`（`SystemInfoResponse`）中下发 `platform: String`（如 `"standalone"` / `"fnos"`）与 `gatewayAuth: Boolean`。
- **前端行为（仅在 `platform === 'fnos'` / `gatewayAuth === true` 时生效）**
  - 进入 `/` 直接跳转 `/dashboard/schedule`（或 `/dashboard`），不渲染 `AuthPage.vue`。
  - `DashboardLayout.vue` 隐藏侧边栏与移动端「退出登录」按钮。
  - `web/src/utils/settingSections.ts` 与 `DashboardSettingPage.vue` 隐藏 `password`、`passkey`、`oidc` 三个设置分组（URL query 直接指定时回退到 `system`）。
- **旧版端口 FPK 覆盖升级兼容**
  - 保留既有 SQLite 数据库中的任务与账号记录，直接忽略历史本地密码/Passkey/OIDC 配置，不做破坏性删表。

---

## 四、飞牛核心能力二：目录授权（兼容快捷配置与表达式路径）

### 4.1 资源与 Scope 声明

契约参考：[应用资源](https://developer.fnnas.com/docs/core-concepts/resource/)、[开放 API 调用方式](https://developer.fnnas.com/api/calling/)、[授权与文件概览](https://developer.fnnas.com/api/authorization/overview/)。

更新 `pkg/fnos/template/config/resource`，声明最小必要 `api-scope`，并移除容易引发困惑的嵌套 `data-share`（`xas` / `xas/data`）：

```json
{
  "api-scope": [
    "trim.file.sharedAccess",
    "trim.file.path"
  ]
}
```

### 4.2 表单双模式交互（`CronFormDialog.vue`）

前端通过官方 JS SDK [`@trimjs/web-app`](https://www.npmjs.com/package/@trimjs/web-app) 调用宿主能力，接口定义见 [应用共享授权路径](https://developer.fnnas.com/api/authorization/shared-access/)、[页面路由](https://developer.fnnas.com/api/page/routing/) 与 [错误码](https://developer.fnnas.com/api/error-codes/)。

`CronFormDialog.vue` 已通过 `useExpressionPath` 区分**快捷路径模式**与**表达式路径模式**，`platform === 'fnos'` 下分别采用针对性交互（`standalone` 模式 UI 完全不变）：

1. **快捷路径模式（`!useExpressionPath`）**
   - 在保存目录输入框旁提供「选择目录」按钮，调用飞牛原生文件夹选择器：
     - 宿主内（`!sdk.isStandaloneWeb`）：直接调用 `sdk.pickSharedFile({ sidebarGroup: ['myFiles', 'otherShare', 'favorites'] })`，用户确认后飞牛自动为 `xas` 授予目录 ACL 并回填完整物理路径。
     - 独立浏览器（`sdk.isStandaloneWeb === true`）：走 `sdk.openAppAuth('pickSharedFile', ...)` + 同源静态回调页 `web/public/fnos-auth-callback.html` 通过 `postMessage` 回传。
   - 若后端检测到当前固定路径不在已授权共享目录内，展示轻提示并提供「重新授权」按钮调用 `sdk.authorizeSharedFile(targetPath)` 一键恢复权限。
   - 选定固定路径后，可通过 `trim.file.convertPath` 在输入框下方附带展示语义化路径（如 `存储空间1/admin 的文件/Photos`），底层保存仍使用原始物理路径。

2. **表达式路径模式（`useExpressionPath`）**
   - 表达式路径（含 `${...}` 插值）在编辑期无法预测最终落盘路径，因此**保持自由文本输入**，不绑定为固定目录选择器。
   - 切换到表达式模式时，在输入框下方展示一条简洁的飞牛授权提示：
     - 说明系统无法预判表达式最终展开路径，提醒用户确保表达式展开后的公共根目录已授权给本应用；
     - 提供两个轻量辅助动作：「授权父目录」（调用 `sdk.pickSharedFile()` 为公共根目录补授权，不覆盖表达式文本）或「前往应用设置」（调用 `sdk.openAppSetting()`）。

### 4.3 后端飞牛开放 API 客户端

接口协议与鉴权见 [开放 API 调用方式](https://developer.fnnas.com/api/calling/)、[应用共享授权路径](https://developer.fnnas.com/api/authorization/shared-access/)、[路径转换](https://developer.fnnas.com/api/authorization/path-convert/) 与 [错误码](https://developer.fnnas.com/api/error-codes/)。

新增 `FnosOpenApiClient`（仅在 `APP_PLATFORM=fnos`、`TRIM_API_TOKEN` 非空且 `/var/run/trim_open_gateway_apiscope.socket` 存在时激活）：
- 使用 JDK 25 `SocketChannel.open(StandardProtocolFamily.UNIX)` 调用 `POST /api/v1/trimapp`（`Authorization: Bearer ${System.getenv("TRIM_API_TOKEN")}`）。
- 封装两项接口并向前端提供受控业务端点（不暴露 Token 与底层细节）：
  - `trim.file.getSharedAccessibleFolders`：实时查询当前应用共享授权目录，供默认路径推导与固定路径授权校验使用。
  - `trim.file.convertPath`：批量将物理路径转换为语义化展示路径。

---

## 五、低侵入原生体验融合

所有增强项均封装在前端 `web/src/utils/fnosBridge.ts` 适配层中，仅在 `platform === 'fnos'` 时启用，`standalone` 环境完全无感：

| 能力 | 位置 | 实现方式 | 官方接口文档 |
|---|---|---|---|
| **执行详情一键打开文件管理器** | `web/src/components/CrontabHistoryDetailsDialog.vue` | 在已下载资源的 `data.filePath` 旁增加快捷图标按钮，调用 `sdk.openFileManager(parentDir)` 直接定位到飞牛文件管理器中的对应目录 | [页面路由](https://developer.fnnas.com/api/page/routing/) |
| **宿主主题与语言同步** | `web/src/stores/preferences.ts` + `App.vue` | 启动时读取 `sdk.getPlatformConfig()` 同步 `theme`（`light`/`dark`）与 `language`（`zh-CN`/`en-US`）；Web 宿主（`isWeb && !isStandaloneWeb`）下通过 `$on('os/theme')` / `$on('os/language')` 实时联动 | [平台配置](https://developer.fnnas.com/api/platform-config/) / [页面交互](https://developer.fnnas.com/api/page/ui/) |
| **系统时区透传** | `pkg/fnos/template/cmd/main` | 将 `TRIM_SYS_TIMEZONE` 导出为 `TZ`，确保 Cron 触发、日志与 EXIF 时间基准与 NAS 系统时区一致 | [环境变量](https://developer.fnnas.com/docs/core-concepts/environment-variables/) |
| **手机 App 容器与外链适配** | `app/ui/config` + `fnosBridge.ts` | `feature.app` 跟随宿主主题并隐藏复制内网链接；外部链接在飞牛宿主内经 `sdk.openURL(url, '_blank')` 打开 | [应用入口](https://developer.fnnas.com/docs/core-concepts/app-entry/) / [页面路由](https://developer.fnnas.com/api/page/routing/) |
| **窗口标题同步** | `web/src/router/index.ts` | 路由切换时同步调用 `sdk.setTitle(title)` 更新飞牛桌面窗口标题 | [页面交互](https://developer.fnnas.com/api/page/ui/) |

---

## 六、非目标项

- **`pickUserFile` / `trim.file.userAccess` / `trim.file.userAcl`**：XAS 为管理员托管的后台同步工具，统一使用共享目录授权（`trim.file.sharedAccess`）。
- **`fileTypes` 文件关联**：XAS 非媒体查看器，不接管文件管理器双击打开。
- **`wizard/install` 安装向导**：零配置一键安装体验更佳。
- **过度侵入任务列表 UI**：不在主任务列表堆砌平台专属按钮，文件管理器跳转聚焦在执行详情的下载路径上。

---

## 七、分阶段实施与验证清单

### 7.1 实施顺序
1. **阶段 A：通用能力（`SERVER_CONTEXT_PATH` + `SERVER_UNIX_SOCKET`）+ `APP_PLATFORM=fnos` 统一网关免登录**
   - 通用化实现 `SERVER_CONTEXT_PATH` 前置 Filter、前端相对资源与动态 `BASE_URL`，以及 `SERVER_UNIX_SOCKET` 内嵌 JDK 25 UDS 桥接器（含 Loopback 源端口白名单）。
   - 实现 `APP_PLATFORM` 宿主机平台枚举与 `fnos` 平台托管鉴权（校验可信 UDS + `X-Trim-Isadmin: true`、自动初始化、禁用本地认证端点）。
   - 前端根据下发的平台标识跳过 `AuthPage.vue`、隐藏登出按钮与 `password`/`passkey`/`oidc` 设置分组。
   - 更新 `pkg/fnos/template/`（`manifest.template`、`app/ui/config`、`cmd/main`）。
   - 执行 `./gradlew updateNativeMetadata && ./gradlew checkNativeMetadata`。
2. **阶段 B：双模式目录授权 + 轻量化原生体验融合**
   - 更新 `pkg/fnos/template/config/resource`（`api-scope` + 移除嵌套 `data-share`）。
   - 后端实现 `FnosOpenApiClient`（`getSharedAccessibleFolders`、`convertPath`）。
   - 前端引入 `@trimjs/web-app` 与 `fnosBridge.ts`，落地 `CronFormDialog.vue` 快捷选目录 / 表达式授权提示、`CrontabHistoryDetailsDialog.vue` 一键打开文件管理器、主题/语言同步及窗口标题联动。

### 7.2 验收检查项
- **非 fnOS 无感回归（必检）**：默认环境（`APP_PLATFORM=standalone`，未设置 `SERVER_CONTEXT_PATH` 与 `SERVER_UNIX_SOCKET`）下，验证密码初始化、登录、Passkey、OIDC、表单路径填写、执行详情展示与现版完全一致；单独设置 `SERVER_CONTEXT_PATH=/xas` 时，验证普通反代子路径独立可用。
- **自动化检查**：
  - 后端：`./gradlew clean compileKotlin`、新增单元测试（`SERVER_CONTEXT_PATH` 前缀剥离、UDS 源端口白名单、非管理员 403、开放 API 响应解析）、`./gradlew checkNativeMetadata`。
  - 前端：`yarn lint`、`yarn format`、`yarn build`，确认 `dist/index.html` 引用均为 `./` 相对路径。
- **飞牛实机验收（开发期可用 `docs/fnos-dev-testing.md` JAR 模式快测，发版前走 Native Image 正式包回归）**：
  - 桌面 `iframe` 窗口打开 `/app/com-coooolfan-xas/` 免登录直达控制台，设置页无密码/Passkey/OIDC 项，宿主机不监听对外 `8232` 端口，FN Connect 外网访问正常。
  - 非管理员账号无入口且直接请求返回 403。
  - 快捷路径模式点「选择目录」完成授权并回填路径；切换表达式路径模式显示授权提示且支持授权父目录或跳转应用设置。
  - 执行详情中点击下载路径旁按钮可跳转飞牛文件管理器对应目录；宿主切换浅色/暗黑主题与中英文时实时跟随。
  - 旧版端口 FPK 覆盖升级后，原有任务与账号数据完整保留。

---

## 八、官方参考文档汇总

| 模块 / 接口 | 官方文档链接 |
|---|---|
| 飞牛统一网关（`gatewayPrefix` / `gatewaySocket` / `X-Trim-*` Header） | https://developer.fnnas.com/docs/core-concepts/gateway-registration/ |
| 应用入口（`app/ui/config` / `iframe` / `feature.app`） | https://developer.fnnas.com/docs/core-concepts/app-entry/ |
| Manifest 规范（`checkport` / `os_min_version` / `micro_app`） | https://developer.fnnas.com/docs/core-concepts/manifest/ |
| 环境变量（`TRIM_APPDEST` / `TRIM_API_TOKEN` / `TRIM_SYS_TIMEZONE` 等） | https://developer.fnnas.com/docs/core-concepts/environment-variables/ |
| 应用资源（`config/resource`） | https://developer.fnnas.com/docs/core-concepts/resource/ |
| 开放 API 调用方式（JS SDK、后端 UDS `/api/v1/trimapp`、`api-scope`） | https://developer.fnnas.com/api/calling/ |
| 飞牛前端 JS SDK（`@trimjs/web-app`） | https://www.npmjs.com/package/@trimjs/web-app |
| 平台配置（`getPlatformConfig`） | https://developer.fnnas.com/api/platform-config/ |
| 授权与文件概览 | https://developer.fnnas.com/api/authorization/overview/ |
| 应用共享授权路径（`pickSharedFile` / `authorizeSharedFile` / `trim.file.getSharedAccessibleFolders`） | https://developer.fnnas.com/api/authorization/shared-access/ |
| 路径转换（`trim.file.convertPath`） | https://developer.fnnas.com/api/authorization/path-convert/ |
| 页面路由（`openFileManager` / `openAppSetting` / `openURL`） | https://developer.fnnas.com/api/page/routing/ |
| 页面交互（`setTitle` / `$on('os/theme')` / `$on('os/language')` / `setExitPageTips`） | https://developer.fnnas.com/api/page/ui/ |
| 开放 API 与 JSSDK 错误码 | https://developer.fnnas.com/api/error-codes/ |
