package com.coooolfan.xiaomialbumsyncer.utils

import com.coooolfan.xiaomialbumsyncer.platform.ugos.ugosStorage
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.noear.solon.Solon
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

const val UA =
    """Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/139.0.0.0 Safari/537.36 Edg/139.0.0.0"""

fun Request.Builder.ua() = this.header("User-Agent", UA)

fun Request.Builder.authHeader(authPair: Pair<String, String>) =
    this.header("Cookie", withCookie("userId" to authPair.first, "serviceToken" to authPair.second))

fun withCookie(vararg pairs: Pair<String, String?>): String {
    return pairs.joinToString(" ") { (k, v) -> "$k=${v ?: ""};" }
}

private val httpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)           // 禁用HTTP重定向
        .followSslRedirects(false)        // 禁用HTTPS重定向
        .build()
}

fun client(): OkHttpClient = httpClient

fun ObjectMapper.readTree(body: ResponseBody): JsonNode =
    body.byteStream().use { input -> readTree(input) }

fun ObjectMapper.readJsonpTree(body: ResponseBody): JsonNode =
    body.charStream().buffered().use { input ->
        while (true) {
            when (input.read()) {
                '('.code -> break
                -1 -> error("JSONP callback opening parenthesis not found")
            }
        }
        readTree(input)
    }

// 超时时自动重试一次
fun OkHttpClient.executeWithRetry(request: Request): Response {
    return try {
        newCall(request).execute()
    } catch (_: SocketTimeoutException) {
        // 超时后无条件重试一次
        newCall(request).execute()
    }
}

fun throwIfNotSuccess(respCode: Int) {
    val i = respCode / 100
    if (i != 2 && i != 3) throw IllegalStateException("Request failed with HTTP code $respCode")
}

private class DownloadTarget(private val path: Path) {
    fun outputStream(): java.io.OutputStream {
        val storage = Solon.context().ugosStorage
        if (storage.isUgos) return storage.openDownload(path)
        val file = path.toFile()
        file.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        return file.outputStream()
    }
}

// 保存 ResponseBody 到指定文件，自动创建父目录，流式写
fun ResponseBody.saveToFile(targetPath: Path) {
    val targetFile = DownloadTarget(targetPath)

    byteStream().use { inputStream ->
        targetFile.outputStream().use { outputStream ->
            inputStream.copyTo(outputStream, bufferSize = 8192)
        }
    }
}