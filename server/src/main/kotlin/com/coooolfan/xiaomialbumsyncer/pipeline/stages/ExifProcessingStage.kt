package com.coooolfan.xiaomialbumsyncer.pipeline.stages

import com.coooolfan.xiaomialbumsyncer.model.CrontabHistoryDetail
import com.coooolfan.xiaomialbumsyncer.model.SystemConfig
import com.coooolfan.xiaomialbumsyncer.model.exifFilled
import com.coooolfan.xiaomialbumsyncer.model.id
import com.coooolfan.xiaomialbumsyncer.platform.ugos.UgosStorage
import com.coooolfan.xiaomialbumsyncer.utils.ExifRewriteConfig
import com.coooolfan.xiaomialbumsyncer.utils.rewriteExifTime
import com.coooolfan.xiaomialbumsyncer.utils.toTimeZone
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import kotlin.io.path.Path

/**
 * EXIF 处理阶段
 */
@Managed
class ExifProcessingStage(
    private val sql: KSqlClient,
    private val storage: UgosStorage,
) {

    private val log = LoggerFactory.getLogger(ExifProcessingStage::class.java)

    fun process(context: CrontabHistoryDetail, systemConfig: SystemConfig): CrontabHistoryDetail {
        if (context.exifFilled) {
            log.info("资产 {} 的 EXIF 已处理或者被标记为无需处理，跳过 EXIF 处理阶段", context.asset.id)
            return context
        }

        if (context.crontabHistory.crontab.config.rewriteExifTime) {
            val rewriteExifTimeZone = context.crontabHistory.crontab.config.rewriteExifTimeZone
            if (rewriteExifTimeZone == null) {
                log.warn("未指定有效的时区，填充 EXIF 时间操作将被跳过。时区字符串：$rewriteExifTimeZone")
                return context
            }

            storage.validateFile(Path(context.filePath))
            val config = ExifRewriteConfig(
                Path(systemConfig.exifToolPath),
                rewriteExifTimeZone.toTimeZone()
            )

            log.info("开始处理资产 {} 的 EXIF 时间", context.asset.id)
            try {
                rewriteExifTime(context.asset, Path(context.filePath), config)
            } catch (e: RuntimeException) {
                if (e.message?.lowercase()?.contains("not a valid") ?: false) {
                    log.warn("资产 {} 的 EXIF 处理失败, 此文件的 EXIF 标签未被更改。", context.asset.id, e)
                } else {
                    throw e
                }
            }
            log.info("资产 {} 的 EXIF 时间处理完成", context.asset.id)

        }

        sql.executeUpdate(CrontabHistoryDetail::class) {
            set(table.exifFilled, true)
            where(table.id eq context.id)
        }
        return CrontabHistoryDetail(context) {
            exifFilled = true
        }
    }

}
