# 小米云实时事件推送协议与集成参考（MiPush）

本文档说明小米云相册的实时变更推送协议（基于 MiPush TLS 长连接）以及本项目中的集成架构。

## 1. 架构概览

小米云相册采用经典的 **Push-to-Pull（推送提示 + 增量拉取）** 架构：

1. **推送通道（Push）**：客户端与 `app.chat.xiaomi.net:5170` 建立原生 TCP + TLS 长连接，完成 `CBIND` 绑定后被动接收服务端下发的 `SECMSG` 事件；事件仅携带业务名与最新全局水位（`<item name="micloud.gallery.sync">...</item>`），不包含具体资产元数据。
2. **增量拉取（Pull）**：客户端收到相册水位推进通知后，直接调用全库实时增量流 `GET /gallery/allitems?groupId=0&tag=<syncTag>&simpleResult=false` 做实时预检与增量拉取（不依赖存在服务端异步缓存延迟的 `/gallery/album/full` 作为触发门禁）。

特点与边界：

- 仅需现有账号已保存的 `userId` 和 `passToken`，无需额外登录态或闭源原生依赖；
- `micloud.gallery.sync` 水位与 `/gallery/allitems?groupId=0` 返回的记录 `tag` / `syncTag` 属于同一强实时单调递增序列（`/gallery/album/full` 的 `incrementalTag` 存在异步刷新延迟，不用于实时预检）；
- 删图、新增、修改元数据等操作均会推进水位并触发推送，连续操作（如批量删图/连拍）会在几十毫秒内连续触发多条推送；
- 录音（`remoteKey = -1`）与共享相册不在 `micloud.gallery.sync` 水位推送体系内，仍依赖定时任务兜底。

---

## 2. 凭据换取（`sid = micloud`）

长连接绑定使用 `sid=micloud` 对应的 `serviceToken` 与会话签名密钥 `ssecurity`，二者均可通过账号已有的 `userId + passToken` 按需换取。

### 2.1 第一步：获取 `ssecurity`、`nonce` 与重定向地址

```text
GET https://account.xiaomi.com/pass/serviceLogin?_locale=zh_CN&_snsNone=true&sid=micloud&_json=true
Cookie: userId=<userId>; passToken=<passToken>; deviceId=<deviceId>; uDevId=<uDevId>
```

- `deviceId`：持久化保存在账号凭据（`ProviderAccount.credentials` JSON）中的设备标识（格式 `wb_<UUID>`）。扫码登录时保留登录会话使用的 `deviceId`，手动创建时自动生成，存量账号首次刷新凭据时自动补齐；`i.mi.com` 会话刷新、`sid=micloud` 换取以及 MiPush `CBIND` 统一复用同一 `deviceId`，既贴近真实设备行为，也避免多个实例登录同一账号时因固定派生 `deviceId` 冲突互踢；
- `uDevId`：`Base64(SHA-1("<userId><deviceId>"))`；
- 响应体以 `&&&START&&&` 开头，去掉前缀后按 JSON 解析：
  - `code == 0` 表示成功；`code == 70016` 表示 `passToken` 已失效；
  - 提取 `location`、`ssecurity` 和 `nonce`（`nonce` 为大整数，需保留原始十进制字符串避免浮点精度丢失）。

### 2.2 第二步：计算 `clientSign` 并换取 `serviceToken`

```text
clientSign = Base64(SHA-1("nonce=<nonce>&<ssecurity>"))
GET <location>&clientSign=<urlEncode(clientSign)>
```

禁用自动重定向；从响应头 `Set-Cookie` 中读取 `serviceToken`（兼容 `micloud_serviceToken`）。

---

## 3. TCP + TLS 二进制协议规格

### 3.1 连接参数

- **Host**：`app.chat.xiaomi.net`（默认地址全部解析 IP 建连失败时自动回退至 `cn.app.chat.xiaomi.net` 并依次尝试多 A 记录，应对部分地区运营商 GeoDNS 返回的接入节点未开放 `5170` TLS 端口的情况）
- **Port**：`5170`
- **Transport**：标准 TLS（开启证书校验，证书覆盖 `*.app.chat.xiaomi.net` 与 `app.chat.xiaomi.net`），非 HTTP / WebSocket / SSE。

### 3.2 帧结构（Big-Endian）

```text
+--------+---------+-------+-----------+------------+----------------+-----------------+----------+
| magic  | version | flags | headerLen | payloadLen | header (PB)    | payload         | checksum |
| 2B     | 2B      | 2B    | 2B        | 4B         | headerLen B    | payloadLen B    | 4B       |
+--------+---------+-------+-----------+------------+----------------+-----------------+----------+
```

| 字段 | 类型 | 固定值 / 说明 |
|---|---|---|
| `magic` | `uint16` | 固定 `0xC2FE`（十进制 `49918`） |
| `version` | `uint16` | 固定 `6` |
| `flags` | `uint16` | 固定 `2` |
| `headerLen` | `uint16` | Protobuf `ClientHeader` 字节长度 |
| `payloadLen` | `uint32` | 载荷字节长度（单包上限建议限制在 16 MiB） |
| `header` | `bytes` | Protobuf 编码的 `ClientHeader` |
| `payload` | `bytes` | Protobuf 编码载荷，或 `SECMSG` 时的 UTF-8 XML 文本 |
| `checksum` | `uint32` | 对偏移 `0` 至 `12 + headerLen + payloadLen`（不含校验和自身）计算的 **Adler-32**（`a=1, b=0, mod=65521`） |

### 3.3 Protobuf 字段定义

#### `ClientHeader`

| Field | Wire Type | 名称 | 说明 |
|---:|---|---|---|
| 1 | varint | `chid` | 通道 ID，固定 `2` |
| 2 | varint | `uuid` | 小米 `userId`（无符号 64 位整数） |
| 3 | bytes/string | `server` | 固定 `"xiaomi.com"` |
| 4 | bytes/string | `resource` | 客户端资源标识，格式 `<prefix>-<deviceId>` |
| 5 | bytes/string | `cmd` | 命令名：`"CBIND"` / `"KICK"` / `"SECMSG"` / `"PING"` |
| 7 | bytes/string | `id` | 包 ID（如 `xas_<epochMs>_<seq>`） |
| 8 | varint | `dir_flag` | 上行固定 `2` |
| 9 | varint | `cipher` | 加密方式，固定 `0`（外层已走 TLS） |
| 10 | varint | `err_code` | 下行错误码 |
| 11 | bytes/string | `err_str` | 下行错误信息 |

#### `CBindRequest`（上行 `cmd = "CBIND"` 载荷）

| Field | Wire Type | 名称 | 说明 |
|---:|---|---|---|
| 1 | varint | `version` | 协议版本，固定 `106` |
| 2 | bytes/string | `model` | 设备型号标识（如 `"MiClaw-Desktop"`） |
| 3 | bytes/string | `os` | 操作系统名称（`Linux` / `macOS` / `Windows`） |
| 4 | bytes/string | `udid` | 与 `serviceLogin` 一致的 `deviceId` |
| 5 | varint | `sdk` | SDK 版本号，固定 `33` |
| 6 | bytes/string | `connpt` | 连接点，传空串 `""` |
| 7 | bytes/string | `host` | 固定 `"xiaomi.com"` |
| 8 | bytes/string | `locale` | 区域，固定 `"zh_CN"` |
| 10 | varint | `andver` | 固定 `0` |
| 11 | bytes/string | `token` | `sid=micloud` 的 `serviceToken` |
| 12 | bytes/string | `kick` | 固定 `"0"` |
| 13 | bytes/string | `method` | 鉴权方式，固定 `"XIAOMI-PASS"` |
| 14 | bytes/string | `client_attrs` | 传空串 `""` |
| 15 | bytes/string | `cloud_attrs` | 传空串 `""` |
| 16 | bytes/string | `sig` | 握手签名（计算规则见下） |

#### `CBindResponse`（下行 `cmd = "CBIND"` 载荷）

| Field | Wire Type | 名称 | 说明 |
|---:|---|---|---|
| 1 | bytes/string | `challenge` | 服务端挑战串 |
| 2 | bytes/string | `host` | 接入节点标识 |
| 4 | varint (bool) | `result` | 非 0 表示绑定成功 |
| 5 | bytes/string | `error_type` | 失败类型 |
| 6 | bytes/string | `error_reason` | 失败原因（如 `token-expired`、`invalid-token`、`invalid-sig`） |
| 7 | bytes/string | `error_desc` | 失败描述 |

#### `KickPayload`（下行 `cmd = "KICK"` 载荷）

| Field | Wire Type | 名称 | 说明 |
|---:|---|---|---|
| 1 | bytes/string | `type` | 踢下线类型 |
| 2 | bytes/string | `reason` | 原因（如 `token-expired`、`invalid-token`） |
| 3 | bytes/string | `desc` | 描述 |

### 3.4 `CBIND` 签名算法

将下列参数按固定顺序拼接后计算 SHA-1 并做标准 Base64 编码：

```text
XIAOMI-PASS&chid=2&client_attrs=&cloud_attrs=&from=<userId>@xiaomi.com/<resource>&id=<packetId>&kick=0&to=xiaomi.com&token=<serviceToken>&<ssecurity>
```

```text
sig = Base64(SHA-1(UTF-8(raw)))
```

### 3.5 心跳保活

- `CBIND` 成功后，每 **180 秒**发送一个空包（`header = []`，`payload = []`，照常封装 `0xC2FE` 帧头与 Adler-32 校验和）；
- 服务端会回复 `cmd = "PING"` 或空包响应，客户端无需再次应答。

### 3.6 下行事件载荷（`cmd = "SECMSG"`）

`SECMSG` 的载荷为 UTF-8 XML 文本，无需回复 ACK：

- **新 `deviceId` 首次建连**时，服务端会下发一次 `<iq type="result" ...>` 全业务水位快照；
- **复用同一 `deviceId` 重连后**，仅在云端发生变更时下发增量 `<iq type="set" ...>`：

```xml
<iq type="set" from="<userId>@xiaomi.com" to="<userId>@xiaomi.com" id="<msgId>" chid="2">
  <watermark xmlns="xm:pns">
    <item name="micloud.gallery.sync">1234567890</item>
  </watermark>
</iq>
```

客户端提取 `<item name="micloud.gallery.sync">` 的数值，并与本地水位做数值比较。

### 3.7 异常处理与重连策略

- 若 `CBIND` 响应或 `KICK` 报 `token-expired` / `invalid-token` / `invalid-sig`：立即清除缓存的 `micloud` 会话凭据，重新向 Passport 换取 `(serviceToken, ssecurity)` 后重连；
- 若换取凭据时报 `passToken` 失效（`code == 70016`）：触发一次性的账号认证失效告警并停止该账号的推送重连，待用户更新 `passToken` 后再恢复；
- 网络断开或包解析异常：按退避序列（`3s → 6s → 12s → 30s → 60s`）自动重连。

---

## 4. 本项目集成设计

### 4.1 任务配置与约束

- `CrontabConfig.subscribeCloudEvents`（默认 `false`）：控制任务是否开启云端事件触发；
- **前置条件**：仅限小米云账号（`CloudProvider.XIAOMI`）且同步模式为位点增量（`CrontabSyncMode.CURSOR`）；
- **开关语义**：沿用 `Crontab.enabled` 作为任务总开关。启用状态下勾选「云端事件触发」即形成 **Cron 定时兜底 + MiPush 即时触发**；在列表页关闭任务开关时，定时调度与事件推送监听同时停用。

### 4.2 连接管理与触发流程

1. **按账号复用连接（`MiPushManager`）**：同一小米账号下即使有多个任务开启订阅，也仅维护一条 TCP + TLS 长连接；在任务启停/编辑/删除、账号更新/删除、应用关闭时对账连接集合。
2. **防抖合并**：收到 `micloud.gallery.sync` 水位推进后，对同一账号做 5 秒防抖合并，避免连拍或批量删除触发高频同步。
3. **实时预检防空跑**：推送触发某任务前，先比对任务已选相册的本地 `syncCursors` 与推送水位 `W`：
   - 若所有已选相册的本地位点均已严格领先于 `W`（如重连快照），零 HTTP 请求直接跳过；
   - 否则由该账号下所有待检任务共享一次 `GET /gallery/allitems?groupId=0&tag=<最小基准位点>&simpleResult=false` 全库流扫描，按每条变更的 `groupId` 判断是否命中任务勾选的相册：
     - 变更均落在未勾选相册时直接跳过，不创建空 `CrontabHistory` 也不发通知，并记住已扫描到的 `syncTag` 避免重复扫描；
     - 命中勾选相册时立即触发标准的 `CrontabPipeline` 增量同步流程。
4. **运行中补跑（Trailing Rerun）**：若推送到达时目标任务正在运行，在 `TaskScheduler` 记录待补跑标记，当前轮结束后自动补跑一次，避免漏掉执行期间新上传的资产。
