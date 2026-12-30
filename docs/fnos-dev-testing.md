# 飞牛 fnOS 开发机快速打包与安装指南（JAR 模式）

正式发行的 fnOS `.fpk` 使用 GraalVM Native Image，单次编译耗时较长。在已预装 **JRE 25**（推荐 Eclipse Temurin 25 JRE）的飞牛测试机上联调时，可直接将 `solonJar` 封装为自启动单文件 JAR，复用同一套 `pkg/fnos/build.sh` 打包脚本，**无需修改任何生产模板与生命周期脚本**。

---

## 一、测试机前置检查（一次性）

在飞牛测试机上确认 JRE 25 可用，且非 root 专用包用户（`xas`）具备读与执行权限：

```bash
# 假设 JRE 25 安装在 /opt/jre25（如安装在其他路径，替换下方路径即可）
/opt/jre25/bin/java -version
chmod -R a+rX /opt/jre25
```

若 `java` 已加入系统全局 `PATH`（如 `/usr/local/bin/java`），确认 `sudo -u xas java -version`（或 `which java`）可正常执行即可。

---

## 二、本地快速构建 JAR 版 FPK

在仓库根目录执行（需本机具备 Node 24 / Yarn 4、JDK 25 与 `curl`/`python3`）：

### 1. 构建前端并写入后端静态目录
```bash
(cd web && yarn build)
rm -rf server/src/main/resources/static/*
cp -R web/dist/* server/src/main/resources/static/
```
> 若本次仅改动后端代码，可跳过此步。

### 2. 编译后端 Fat JAR
```bash
# 如本机默认 JAVA_HOME 不是 JDK 25，可在命令前加 JAVA_HOME=/path/to/jdk-25
(cd server && ./gradlew solonJar)
```
产物位于 `server/build/libs/XiaomiAlbumSyncer-<version>.jar`（不带 `-plain` 后缀）。

### 3. 封装为单文件可执行产物（Shebang + JAR）
将启动脚本头与 Fat JAR 拼接为单个可执行文件，使其在进程 PID 管理、`SIGTERM` 优雅停机与日志重定向上与 Native 二进制完全等价：

```bash
JAR_FILE="$(ls server/build/libs/XiaomiAlbumSyncer-*.jar | grep -v -- '-plain\.jar$' | head -n 1)"
# 替换为测试机实际的 java 路径；若 java 已在系统 PATH 中可保持默认
FNOS_JAVA_BIN="/opt/jre25/bin/java"

mkdir -p /tmp/xas-fnos-dev
cat <<EOF > /tmp/xas-fnos-dev/xiaomi-album-syncer
#!/bin/sh
JAVA_BIN="${FNOS_JAVA_BIN}"
[ -x "\$JAVA_BIN" ] || JAVA_BIN="\$(command -v java)"
exec "\$JAVA_BIN" \
  -XX:+UseG1GC -XX:+UseCompactObjectHeaders -Xmx512m \
  --enable-native-access=ALL-UNNAMED \
  -jar "\$0" "\$@"
EOF
cat "${JAR_FILE}" >> /tmp/xas-fnos-dev/xiaomi-album-syncer
chmod 755 /tmp/xas-fnos-dev/xiaomi-album-syncer
```

### 4. 调用生产脚本打包 `.fpk`
`--platform` 填写测试机架构（`x86` 或 `arm`），`--version` 须为纯数字格式 `x.y.z` 或 `x.y.z-r`（如 `0.23.1-1`）：

```bash
# 本地未签名调试包（建议加 --cache-dir 复用 fnpack 与 exiftool 缓存）
bash pkg/fnos/build.sh \
  --version 0.23.1-1 \
  --platform x86 \
  --binary /tmp/xas-fnos-dev/xiaomi-album-syncer \
  --output /tmp/xas-fnos-dev/xas-dev.fpk \
  --cache-dir /tmp/fnos-build-cache \
  --nosign
```

若测试机需要已签名包，去掉 `--nosign` 并传入本地签名材料即可：
```bash
bash pkg/fnos/build.sh \
  --version 0.23.1-1 \
  --platform x86 \
  --binary /tmp/xas-fnos-dev/xiaomi-album-syncer \
  --output /tmp/xas-fnos-dev/xas-dev.fpk \
  --cache-dir /tmp/fnos-build-cache \
  --key /path/to/developer.key \
  --cert /path/to/developer.crt
```

---

## 三、安装到飞牛测试机

### 方式 A：SSH 命令行安装（推荐，适合反复覆盖）
将 `.fpk` 传到测试机并调用 `appcenter-cli` 安装：

```bash
scp /tmp/xas-fnos-dev/xas-dev.fpk <user>@<fnos-host>:/tmp/xas-dev.fpk
ssh <user>@<fnos-host> "sudo appcenter-cli install-fpk /tmp/xas-dev.fpk"
```

### 方式 B：Web 应用中心手动安装
在飞牛桌面打开 **应用中心 → 手动安装**，上传 `/tmp/xas-fnos-dev/xas-dev.fpk` 即可完成安装或覆盖升级。

---

## 四、日常高频热更新（约 20 秒）

首次通过 `.fpk` 完成安装后，若后续仅改动前后端业务代码、**未改动** `manifest`、`app/ui/config`、`config/resource` 或 `cmd/*`，无需重打和重装 `.fpk`，直接替换目标单文件并重启即可：

```bash
# 1. 本地重新编译前端（可选）与 JAR，并重新生成 /tmp/xas-fnos-dev/xiaomi-album-syncer（见第二节 1~3）

# 2. 停服务 -> 覆盖单文件 -> 启服务
ssh <user>@<fnos-host> "sudo appcenter-cli stop com.coooolfan.xas"
scp /tmp/xas-fnos-dev/xiaomi-album-syncer <user>@<fnos-host>:/tmp/xiaomi-album-syncer
ssh <user>@<fnos-host> "sudo install -m 755 /tmp/xiaomi-album-syncer /var/apps/com.coooolfan.xas/target/server/xiaomi-album-syncer && rm -f /tmp/xiaomi-album-syncer && sudo appcenter-cli start com.coooolfan.xas"
```

### 排查日志
```bash
ssh <user>@<fnos-host> "sudo tail -f /var/apps/com.coooolfan.xas/var/info.log"
```

---

## 五、发版前必做回归

JAR 模式与 Native Image 的主要差异在于 **GraalVM 反射与资源可达性**（如新增 Jackson 序列化 DTO 字段）。所有功能在测试机联调通过后、正式发版前仍需完成：
1. 执行 `./gradlew updateNativeMetadata && ./gradlew checkNativeMetadata` 更新反射元数据；
2. 通过 GitHub Actions **XAS fnOS FPK Build** 打出正式 Native Image 签名 `.fpk`，在测试机安装并做一次完整冒烟回归。

---

## 参考链接

- 飞牛 `fnpack` 打包工具文档：https://developer.fnnas.com/docs/cli/fnpack/
- 飞牛 `appcenter-cli` 设备端命令行文档：https://developer.fnnas.com/docs/cli/appcentercli/
- Eclipse Temurin 25 JRE（Linux）下载：https://adoptium.net/temurin/releases/?version=25&package=jre&os=linux
