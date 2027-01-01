package com.coooolfan.xiaomialbumsyncer.utils

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException
import java.nio.file.FileSystemException

class StageFailureTest {
    @Test fun preservesStageAndSafeCauseOnly() {
        val secret = "https://example.invalid/file?sig=private Cookie: private"
        val xiaomi = stageFailure("下载", IllegalStateException("小米返回错误码 50051 ($secret), retriable=true"))
        assertTrue(xiaomi.contains("下载阶段失败"))
        assertTrue(xiaomi.contains("50051"))
        assertFalse(xiaomi.contains("private"))
        assertEquals("下载阶段失败：请求失败（HTTP 503）", stageFailure("下载", IllegalStateException("Request failed with HTTP code 503")))
        assertEquals("下载阶段失败：网络请求超时", stageFailure("下载", RuntimeException(secret, SocketTimeoutException(secret))))
        assertEquals("文件时间阶段失败：文件系统为只读", stageFailure("文件时间", FileSystemException(secret, null, "Read-only file system")))
        val exif = stageFailure("EXIF", RuntimeException("ExifTool failed (exit code: 2): $secret"))
        assertTrue(exif.contains("退出码 2"))
        assertFalse(exif.contains("private"))
        assertEquals("校验阶段失败：IllegalArgumentException", stageFailure("校验", IllegalArgumentException(secret)))
    }
}
