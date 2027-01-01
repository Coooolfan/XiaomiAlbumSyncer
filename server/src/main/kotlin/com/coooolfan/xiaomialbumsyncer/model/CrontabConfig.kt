package com.coooolfan.xiaomialbumsyncer.model

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.babyfish.jimmer.sql.Serialized

@Serialized
@JsonIgnoreProperties(ignoreUnknown = true)
data class CrontabConfig(

    // cron 表达式
    // eg: "0 0 * * * ?" 每天午夜
    val expression: String,

    val timeZone: String,

    val targetPath: String,

    val downloadImages: Boolean,

    val downloadVideos: Boolean,

    val rewriteExifTime: Boolean,

    val rewriteExifTimeZone: String?,

    val skipExistingFile: Boolean = true,

    val rewriteFileSystemTime: Boolean = false,

    val checkSha1: Boolean = false,

    val fetchFromDbSize: Int = 2,

    val downloaders: Int = 8,

    val verifiers: Int = 2,

    val exifProcessors: Int = 2,

    val fileTimeWorkers: Int = 2,

    val downloadAudios: Boolean = true,

    val notify: Boolean = true,

    val subscribeCloudEvents: Boolean = false,

    // 关闭自适应时使用 downloaders 指定的并发数。
    val adaptiveDownloads: Boolean = false,

    // 仅在 ExifTool 支持 -stay_open 和逐条命令状态时启用。
    val reuseExifTool: Boolean = false,
)
