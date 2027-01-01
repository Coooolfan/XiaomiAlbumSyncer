package com.coooolfan.xiaomialbumsyncer.platform.ugos

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.platform.unixSocketClient
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import okhttp3.Request
import org.noear.solon.annotation.Managed

@Managed
class UgosStorage(private val runtime: AppRuntimeConfig, private val mapper: ObjectMapper) {
    internal val isUgos: Boolean get() = runtime.isUgos
    internal var socket = Path.of("/run/ugreen.pub/ugreen_openapi.sock")
    internal var shared = System.getenv("UGAPP_SHARED_DIR")?.let { Path.of(it).normalize() }
    data class Folder(val path: Path, val label: String)

    private var previous = emptyList<Folder>()
    private var refreshed = 0L

    fun folders(refresh: Boolean = true): List<Path> = mappings(refresh).map { it.path }

    @Synchronized
    fun mappings(refresh: Boolean = true): List<Folder> {
        if (!runtime.isUgos) return emptyList()
        val base = shared?.takeIf { it.isAbsolute && Files.isDirectory(it) } ?: return emptyList()
        val now = System.nanoTime()
        if (!refresh && refreshed != 0L && now - refreshed < TimeUnit.SECONDS.toNanos(3)) return previous
        // Older firmware exposes the granted folders as links without an OpenAPI socket.
        val paths = if (Files.notExists(socket)) {
            Files.list(base).use { entries ->
                entries.filter { Files.isSymbolicLink(it) }.map { Folder(it, it.fileName.toString()) }.toList()
            }
        } else {
            queryMappings()
        }
        previous = paths.filter { (path) ->
            path != base && path.startsWith(base) && Files.isDirectory(path) && Files.isWritable(path)
        }.distinctBy { it.path }.sortedBy { it.path }
        refreshed = now
        return previous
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
                    val path = Path.of(it.path("path").asText()).normalize()
                    // nas_path is for display only. All writes use the sandbox mapping.
                    val label = it.path("nas_path").asText("").trimEnd('/').ifBlank { path.toString() }
                    Folder(path, label)
                }
        }
    }

    fun validate(value: String, template: Boolean = false) {
        if (!runtime.isUgos) return
        val candidate = Path.of(value)
        require(candidate.isAbsolute && candidate == candidate.normalize()) { "请选择已授权的绝对路径，不能包含 . 或 .." }
        val grant = folders(refresh = template).firstOrNull { candidate.startsWith(it) && Files.isWritable(it) }
        require(grant != null && (template || candidate != grant)) { "请在绿联应用设置中为目标目录授予读写权限" }
        // The mapping itself is a system-managed symlink. Reject any additional link below it.
        var current = candidate
        while (current != grant) {
            require(!Files.isSymbolicLink(current)) { "同步路径中不能包含额外的软链接" }
            current = current.parent
        }
    }
}
