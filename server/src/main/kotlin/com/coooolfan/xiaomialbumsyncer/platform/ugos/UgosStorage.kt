package com.coooolfan.xiaomialbumsyncer.platform.ugos

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.platform.unixSocketClient
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import okhttp3.Request
import org.noear.solon.annotation.Managed
import org.noear.solon.core.AppContext

internal val AppContext.ugosStorage: UgosStorage
    get() = getBean(UgosStorage::class.java)

@Managed
class UgosStorage(private val runtime: AppRuntimeConfig, private val mapper: ObjectMapper) {
    internal val isUgos: Boolean get() = runtime.isUgos
    internal var socket = Path.of("/run/ugreen.pub/ugreen_openapi.sock")
    internal var shared = if (isUgos) System.getenv("UGAPP_SHARED_DIR")?.let { Path.of(it).normalize() } else null
    data class Folder(val path: Path, val label: String)

    @Volatile
    private var openApiDetected = false

    fun mappings(): List<Folder> {
        if (!isUgos) return emptyList()
        val base = shared?.takeIf { it.isAbsolute && it.parent != null && Files.isDirectory(it) } ?: return emptyList()
        // 旧固件只提供系统维护的共享目录软链接。已检测到 OpenAPI 后，接口失效不能回退到旧授权。
        val paths = if (openApiDetected || !Files.notExists(socket, NOFOLLOW_LINKS)) {
            openApiDetected = true
            queryMappings()
        } else {
            Files.list(base).use { entries ->
                entries.filter { Files.isSymbolicLink(it) }.map { Folder(it, it.fileName.toString()) }.toList()
            }
        }
        return paths.filter { (path) ->
            path != base && path.startsWith(base) && path == path.normalize() &&
                Files.isDirectory(path) && Files.isReadable(path) && Files.isWritable(path)
        }.distinctBy { it.path }.sortedBy { it.path }
    }

    private val httpClient by lazy { unixSocketClient(3_000) { socket } }

    private fun queryMappings(): List<Folder> {
        val request = Request.Builder()
            .url("http://localhost/v1/storage/shared-directories")
            .header("Connection", "close")
            .build()
        return httpClient.newCall(request).execute().use { response ->
            check(response.code == 200) { "UGOS 目录授权查询失败 (${response.code})" }
            val bytes = response.body.byteStream().readNBytes(1_048_577)
            check(bytes.size <= 1_048_576) { "UGOS 目录列表过大" }
            val root = mapper.readTree(bytes)
            check(root.path("code").asInt(-1) == 0) { "UGOS 目录授权查询失败" }
            root.path("data").path("directories").filter { it.path("permission").asText() == "rw" }
                .map {
                    val path = Path.of(it.path("path").asText())
                    // nas_path 仅供界面展示，文件操作只允许使用沙箱映射路径。
                    val label = it.path("nas_path").asText("").trimEnd('/').ifBlank { path.toString() }
                    Folder(path, label)
                }
        }
    }

    fun validateTarget(value: String) {
        if (!isUgos) return
        val grants = mappings()
        try {
            validate(Path.of(value.trim()), grants, template = true)
        } catch (e: IllegalArgumentException) {
            throw BadRequestException(e.message ?: "无效的备份目录", e)
        }
    }

    fun validateFile(path: Path) {
        if (isUgos) validate(path, mappings())
    }

    internal fun openDownload(path: Path): OutputStream {
        check(isUgos)
        // 请求云端下载地址后重新检查，临时文件必须新建，不能跟随已有链接。
        validateFile(path)
        return Files.newOutputStream(path, CREATE_NEW, NOFOLLOW_LINKS)
    }

    fun validateFiles(paths: Collection<Path>) {
        if (!isUgos || paths.isEmpty()) return
        val grants = mappings()
        paths.forEach { validate(it, grants) }
    }

    private fun validate(candidate: Path, grants: List<Folder>, template: Boolean = false) {
        require(candidate.isAbsolute && candidate == candidate.normalize()) { "请选择已授权的绝对路径，不能包含 . 或 .." }
        val grant = grants.firstOrNull { candidate.startsWith(it.path) }?.path
        require(grant != null && (template || candidate != grant)) { "请在绿联应用设置中为目标目录授予读写权限" }
        // 授权根目录本身可为系统软链接。按层检查其下所有已有路径，避免先穿过软链接探测子路径。
        var current: Path = grant
        for (index in grant.nameCount until candidate.nameCount) {
            current = current.resolve(candidate.getName(index))
            val attrs = try {
                Files.readAttributes(current, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return // 允许尚未创建的下载路径。
            }
            require(!attrs.isSymbolicLink) { "同步路径中不能包含额外的软链接" }
            require(if (template || current != candidate) attrs.isDirectory else attrs.isRegularFile) {
                "同步目录或文件类型不正确"
            }
        }
    }
}
