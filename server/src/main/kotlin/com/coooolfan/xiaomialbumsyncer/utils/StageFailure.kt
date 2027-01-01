package com.coooolfan.xiaomialbumsyncer.utils

import com.coooolfan.xiaomialbumsyncer.icloud.ICloudApiException
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.PassTokenExpiredException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.ReadOnlyFileSystemException
import java.time.DateTimeException
import javax.net.ssl.SSLException

// 只返回固定文案、状态码和异常类型。原始报文、路径及异常堆栈可能包含签名地址或凭据。
internal fun stageFailure(stage: String, error: Throwable): String {
    val reason = generateSequence(error) { it.cause }.take(8).firstNotNullOfOrNull(::knownReason)
        ?: error.javaClass.simpleName.ifBlank { "未知错误" }
    return "${stage}阶段失败：$reason"
}

private val xiaomiCode = Regex("""^小米返回错误码 (-?[0-9]{1,10})\b""")
private val httpStatus = Regex("""^(?:Request failed with HTTP code |iCloud 请求失败（HTTP )([0-9]{3})\b""")
private val exifExit = Regex("""^ExifTool failed \(exit code: (-?[0-9]+)\)""")

private fun knownReason(error: Throwable): String? {
    val message = error.message.orEmpty()
    when (error) {
        is ICloudApiException -> return "iCloud 请求失败（HTTP ${error.status}）"
        is PassTokenExpiredException -> return "小米账号登录已失效，请重新登录"
        is SocketTimeoutException -> return "网络请求超时"
        is UnknownHostException -> return "无法解析服务器地址"
        is ConnectException -> return "无法连接服务器"
        is SSLException -> return "TLS 连接失败"
        is EOFException -> return "数据流提前结束"
        is AccessDeniedException, is SecurityException -> return "权限不足，请检查目标目录读写权限"
        is ReadOnlyFileSystemException -> return "文件系统为只读"
        is FileAlreadyExistsException -> return "目标路径已存在"
        is NoSuchFileException -> return "文件或目录不存在"
        is UnsupportedOperationException -> return "当前环境不支持此操作"
        is DateTimeException -> return "日期或时区无效"
    }
    if (error is IOException) {
        val reason = (error as? FileSystemException)?.reason ?: message
        when {
            reason.contains("No space left", true) -> return "存储空间不足"
            reason.contains("quota exceeded", true) -> return "存储配额已用尽"
            reason.contains("read-only file system", true) -> return "文件系统为只读"
            reason.contains("operation not permitted", true) || reason.contains("permission denied", true) ->
                return "权限不足，请检查文件所有者及目标目录读写权限"
            reason.contains("not supported", true) -> return "文件系统不支持此操作"
            reason.contains("no such file", true) -> return "文件或目录不存在"
            reason.contains("connection reset", true) -> return "网络连接被重置"
        }
    }
    xiaomiCode.find(message)?.let { return "小米返回错误码 ${it.groupValues[1]}，将在下一轮重试" }
    httpStatus.find(message)?.let { return "请求失败（HTTP ${it.groupValues[1]}）" }
    exifExit.find(message)?.let { return "ExifTool 执行失败（退出码 ${it.groupValues[1]}）" }
    if (message.endsWith("的 iCloud 文件校验失败，请重试下载")) return "iCloud 文件校验失败，请重试下载"
    return when (message) {
        "ExifTool timeout" -> "ExifTool 执行超时"
        "未指定 EXIF 时间的时区", "请在绿联应用设置中为目标目录授予读写权限", "同步路径中不能包含额外的软链接",
        "storage 响应缺少合法的 data.url", "iCloud 文件大小不一致，请重试下载", "iCloud 文件没有下载地址",
        "iCloud 资产已不可用", "iCloud 原件已不可用", "iCloud 文件资源已不可用", "iCloud 文件缺少校验值",
        "不支持的 iCloud 文件校验格式", "iCloud 需要双重认证，请在账号设置中输入验证码",
        "Apple 账号密码或验证码无效，请重新登录", "iCloud 拒绝访问，请开启网页数据访问并确认高级数据保护已关闭" -> message
        else -> null
    }
}
