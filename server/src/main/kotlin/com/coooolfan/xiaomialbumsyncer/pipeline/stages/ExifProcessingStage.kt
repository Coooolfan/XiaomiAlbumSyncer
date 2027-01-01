package com.coooolfan.xiaomialbumsyncer.pipeline.stages

import com.coooolfan.xiaomialbumsyncer.model.CrontabHistoryDetail
import com.coooolfan.xiaomialbumsyncer.model.SystemConfig
import com.coooolfan.xiaomialbumsyncer.model.exifFilled
import com.coooolfan.xiaomialbumsyncer.model.id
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
) {

    private val log = LoggerFactory.getLogger(ExifProcessingStage::class.java)

    fun process(context: CrontabHistoryDetail, systemConfig: SystemConfig): CrontabHistoryDetail {
        if (context.exifFilled) {
            log.info("资产 {} 的 EXIF 已处理或者被标记为无需处理，跳过 EXIF 处理阶段", context.asset.id)
            return context
        }

        if (context.crontabHistory.crontab.config.rewriteExifTime) {
            val rewriteExifTimeZone = requireNotNull(context.crontabHistory.crontab.config.rewriteExifTimeZone) {
                "未指定 EXIF 时间的时区"
            }

            val config = ExifRewriteConfig(
                Path(systemConfig.exifToolPath),
                rewriteExifTimeZone.toTimeZone()
            )

            log.info("开始处理资产 {} 的 EXIF 时间", context.asset.id)
            rewriteExifTime(context.asset, Path(context.filePath), config)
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
