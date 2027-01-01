package com.coooolfan.xiaomialbumsyncer.pipeline.stages

import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.service.CloudMediaService
import com.coooolfan.xiaomialbumsyncer.utils.DownloadProgress
import kotlinx.coroutines.runBlocking
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.Path

/**
 * 下载阶段处理器
 */
@Managed
class DownloadStage(
    private val api: CloudMediaService,
    private val sql: KSqlClient,
) {

    private val log = LoggerFactory.getLogger(DownloadStage::class.java)

    fun process(context: CrontabHistoryDetail): CrontabHistoryDetail = runBlocking { process(context, null) }

    internal suspend fun process(
        context: CrontabHistoryDetail,
        progress: DownloadProgress?,
        beforeTransfer: () -> Unit = {},
    ): CrontabHistoryDetail {
        if (context.downloadCompleted) {
            log.info("资产 {} 的下载已完成或者被标记为无需处理，跳过下载阶段", context.asset.id)
            return context
        }

        val targetPath = Path(context.filePath)
        targetPath.parent?.let { parent ->
            // Files.createDirectories 会先尝试 mkdir，并以 FileAlreadyExistsException 走正常分支。
            // 下载器并发处理同一目录里的大量资产时，预检查可避免每个文件都分配一次异常及其堆栈。
            if (!Files.isDirectory(parent)) Files.createDirectories(parent)
        }
        val tempPath = targetPath.resolveSibling("${targetPath.fileName}.${context.id}.tmp")
        cleanupTempFile(tempPath)

        val downloaded = if (context.crontabHistory.crontab.config.skipExistingFile && Files.exists(targetPath)) {
            log.info("跳过已存在文件 {}", targetPath)
            true
        } else {
            log.info("开始下载资产 {}", context.asset.id)
            fun download() = api.download(context.crontabHistory.crontab.accountId, context.asset, tempPath)
            val ok = try {
                progress?.transfer {
                    beforeTransfer()
                    download()
                } ?: download()
            } catch (e: Exception) {
                cleanupTempFile(tempPath)
                throw e
            }
            if (ok) {
                moveCompletedDownload(tempPath, targetPath)
                log.info("下载资产 {} 完成", context.asset.id)
            }
            ok
        }

        sql.executeUpdate(CrontabHistoryDetail::class) {
            set(table.downloadCompleted, true)
            set(table.filePath, targetPath.toString())
            if (!downloaded) {
                // 文件在云端已不可下载（如已删除，storage 返回 retriable=false），
                // 后续校验/EXIF/文件时间阶段无可处理内容，一并标记完成，
                // 否则该资产会在每个周期被重新拾取并再次失败
                set(table.sha1Verified, true)
                set(table.exifFilled, true)
                set(table.fsTimeUpdated, true)
            }
            where(table.id eq context.id)
        }
        return if (downloaded) {
            CrontabHistoryDetail(context) {
                downloadCompleted = true
            }
        } else {
            CrontabHistoryDetail(context) {
                downloadCompleted = true
                sha1Verified = true
                exifFilled = true
                fsTimeUpdated = true
            }
        }
    }

    private fun cleanupTempFile(tempPath: Path) {
        try {
            if (Files.deleteIfExists(tempPath)) {
                log.info("已清理下载临时文件 {}", tempPath)
            }
        } catch (e: Exception) {
            log.warn("清理下载临时文件失败: {}", tempPath, e)
        }
    }

    private fun moveCompletedDownload(tempPath: Path, targetPath: Path) {
        try {
            Files.move(tempPath, targetPath, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            // 兼容不支持原子移动的网络或挂载文件系统。
            Files.move(tempPath, targetPath, REPLACE_EXISTING)
        }
    }

}
