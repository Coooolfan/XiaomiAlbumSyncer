# JVM 发行包瘦身方案

**独立 JAR 仅排除 JTokkit，Docker JVM 镜像在此基础上于构建工作流中裁剪非目标平台的 SQLite 原生库。** 两种产物都保留标准 `java -jar` 启动方式。GraalVM Native Image 不在本方案范围内。

以下为 `0.22.0-beta.3` 发行包实测大小，单位为 MiB，按 JAR 文件本身计算。

| 产物 | SQLite 原生库 | JAR 大小 | 相对原包节省 |
| --- | --- | ---: | ---: |
| 原始发行包 | 全部 | 40.98 | — |
| GitHub Release 独立 JAR | 全部 | 37.89 | 3.10 MiB（7.6%） |
| Docker JVM 镜像内的 JAR | Linux glibc，amd64 和 arm64 | 27.47 | 13.51 MiB（33.0%） |

## 两项裁剪

### 1. 所有 JVM 产物排除 JTokkit

`solon-ai-mcp:4.2.0` 经 `solon-ai-core:4.2.0` 引入 `com.knuddels:jtokkit:1.1.0`。发行包中直接引用该分词器的外部类只有 `SemanticSplitter` 和 `TokenSizeTextSplitter`。项目通过 MCP 提供 `xas_query` 工具，未使用这两个 RAG 文本切分器。

在 [server/build.gradle.kts](../server/build.gradle.kts) 中对 MCP 依赖限定排除范围，保留其他 Solon AI 模块。

```kotlin
implementation(libs.solon.ai.mcp) {
    exclude(group = "com.knuddels", module = "jtokkit")
}
```

升级 Solon AI 或新增文本切分功能时，需重新检查该依赖。可在 `server/` 下运行 `./gradlew dependencyInsight --configuration runtimeClasspath --dependency jtokkit` 核对引入路径。

### 2. 仅 Docker JVM 镜像裁剪 SQLite

`sqlite-jdbc:3.55.0.0` 通过 JNI 加载当前平台的 SQLite 原生库。通用 JAR 内含 20 个原生库，压缩后共 11.57 MiB。独立下载用户的平台各异，因此 GitHub Release 保留全部原生库。

[发行工作流](../.github/workflows/build.yml) 将同一份 JAR 用于独立下载和 Docker 构建。在 `build-docker-for-jvm` 任务下载 JAR 产物后、传入 [Dockerfile.jvm](../docker/Dockerfile.jvm) 前，直接移除非目标平台的 SQLite 原生库，避免原包进入镜像层，同时不影响 GitHub Release 发布的完整独立 JAR。

当前基础镜像为 Ubuntu Noble。在 `org/sqlite/native/` 下保留以下两个文件，其他目录和 SQLite 驱动类保持不变。

| Docker 平台 | 保留的文件 |
| --- | --- |
| linux/amd64 | `Linux/x86_64/libsqlitejdbc.so` |
| linux/arm64 | `Linux/aarch64/libsqlitejdbc.so` |

两种架构共用一份 JAR。按架构分别打包只能再节省约 0.58 MiB。若改用 Alpine 等 musl 环境或新增 CPU 架构，需同步调整保留清单。

## 验证要求

- **独立 JAR**：确认不含 JTokkit 类和词表，SQLite 平台清单完整。运行 `java -jar`，验证数据库迁移、读写和 MCP 的 `xas_query` 调用。
- **Docker**：分别在 linux/amd64 和 linux/arm64 验证新库初始化、重启后读取已有数据及 MCP 查询。
- **共享构建配置**：运行 API 端到端测试，并确认 Native Image 构建不受依赖排除影响。

## 其他方案的取舍

| 方案 | 未采用的原因 |
| --- | --- |
| GraalVM 元数据配合 ProGuard | 通用包可再省 3.16 MiB，但需要维护反射和动态加载规则，仍有未解析引用。 |
| Zopfli | 通用包可再省 1.45 MiB，实测压缩耗时约 269 秒。 |
| 整体 gzip 或 XZ 压缩 | 需要额外解压或引导启动器，增加落盘占用。 |
| 精简模型适配器、Jimmer 客户端 | 收益较小。保留现有 MCP、TypeScript SDK 生成和 OpenAPI 功能。 |
