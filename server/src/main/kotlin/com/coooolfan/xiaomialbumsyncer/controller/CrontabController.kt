package com.coooolfan.xiaomialbumsyncer.controller

import cn.dev33.satoken.annotation.SaCheckLogin
import com.coooolfan.xiaomialbumsyncer.model.Crontab
import com.coooolfan.xiaomialbumsyncer.model.CrontabHistoryDetail
import com.coooolfan.xiaomialbumsyncer.model.by
import com.coooolfan.xiaomialbumsyncer.model.dto.CrontabCreateInput
import com.coooolfan.xiaomialbumsyncer.model.dto.CrontabUpdateInput
import com.coooolfan.xiaomialbumsyncer.model.startTime
import com.coooolfan.xiaomialbumsyncer.service.CrontabService
import com.coooolfan.xiaomialbumsyncer.service.currentJvmMode
import org.babyfish.jimmer.Page
import org.babyfish.jimmer.client.FetchBy
import org.babyfish.jimmer.client.meta.Api
import org.babyfish.jimmer.sql.kt.ast.expression.desc
import org.babyfish.jimmer.sql.kt.fetcher.newFetcher
import org.noear.solon.annotation.*
import org.noear.solon.core.handle.MethodType
import java.time.Instant

/**
 * 定时任务管理控制器
 *
 * 提供定时任务相关的API接口，包括定时任务的创建、更新、删除、执行等功能
 * 所有接口均需要用户登录认证（通过类级别注解 @SaCheckLogin 控制）
 *
 * @property service 定时任务服务，用于处理定时任务相关的业务逻辑
 */
@Api
@Managed
@Mapping("/api/crontab")
@Controller
@SaCheckLogin
class CrontabController(private val service: CrontabService) {
    /**
     * 获取所有定时任务列表
     *
     * 此接口用于获取系统中配置的所有定时任务信息
     * 需要用户登录认证才能访问（类级别注解）
     *
     * @return List<Crontab> 返回所有定时任务的列表，包含任务的基本信息和执行历史
     *
     * @api GET /api/crontab
     * @permission 需要登录认证
     * @description 调用CrontabService.queryCrontab()方法获取所有定时任务数据
     */
    @Api
    @Mapping("", method = [MethodType.GET])
    fun listCrontabs(): List<@FetchBy("DEFAULT_CRONTAB") Crontab> {
        return service.queryCrontab(DEFAULT_CRONTAB)
    }

    /**
     * 创建新的定时任务
     *
     * 此接口用于在系统中创建新的定时任务配置
     * 需要用户登录认证才能访问（类级别注解）
     *
     * @param input 定时任务输入参数，包含任务的配置信息
     * @return Crontab 返回创建成功的定时任务对象
     *
     * @api POST /api/crontab
     * @permission 需要登录认证
     * @description 调用CrontabService.createCrontab()方法创建新的定时任务
     */
    @Api
    @Mapping("", method = [MethodType.POST])
    fun createCrontab(@Body input: CrontabCreateInput): @FetchBy("DEFAULT_CRONTAB") Crontab {
        return service.createCrontab(input, DEFAULT_CRONTAB)
    }

    /**
     * 更新指定定时任务
     *
     * 此接口用于更新系统中已存在的定时任务配置
     * 需要用户登录认证才能访问（类级别注解）
     *
     * @param input 定时任务输入参数，包含要更新的配置信息
     * @param crontabId 定时任务ID，用于指定要更新的任务
     * @return Crontab 返回更新后的定时任务对象
     *
     * @api PUT /api/crontab/{crontabId}
     * @permission 需要登录认证
     * @description 调用CrontabService.updateCrontab()方法更新指定定时任务
     */
    @Api
    @Mapping("/{crontabId}", method = [MethodType.PUT])
    fun updateCrontab(@Body input: CrontabUpdateInput, @Path crontabId: Long): @FetchBy("DEFAULT_CRONTAB") Crontab {
        return service.updateCrontab(crontabId, input, DEFAULT_CRONTAB)
    }

    /**
     * 删除指定定时任务
     *
     * 此接口用于从系统中删除指定的定时任务配置
     * 需要用户登录认证才能访问（类级别注解）
     *
     * @param crontabId 定时任务ID，用于指定要删除的任务
     *
     * @api DELETE /api/crontab/{crontabId}
     * @permission 需要登录认证
     * @description 调用CrontabService.deleteCrontab()方法删除指定定时任务
     */
    @Api
    @Mapping("/{crontabId}", method = [MethodType.DELETE])
    fun deleteCrontab(@Path crontabId: Long) {
        service.deleteCrontab(crontabId)
    }

    /**
     * 清理指定定时任务的全部执行历史
     *
     * 删除该定时任务名下所有 CrontabHistory 与级联的 CrontabHistoryDetail，
     * 但保留定时任务本身。
     *
     * @api DELETE /api/crontab/{crontabId}/histories
     * @permission 需要登录认证
     */
    @Api
    @Mapping("/{crontabId}/histories", method = [MethodType.DELETE])
    fun clearCrontabHistory(@Path crontabId: Long) {
        service.clearCrontabHistory(crontabId)
    }

    /**
     * 立即执行指定定时任务
     *
     * 此接口用于立即执行指定的定时任务，不等待预定的执行时间
     * 需要用户登录认证才能访问（类级别注解）
     *
     * @param crontabId 定时任务ID，用于指定要立即执行的任务
     *
     * @api POST /api/crontab/{crontabId}/executions
     * @permission 需要登录认证
     * @description 调用CrontabService.executeCrontab()方法立即执行指定定时任务
     */
    @Api
    @Mapping("/{crontabId}/executions", method = [MethodType.POST])
    fun executeCrontab(@Path crontabId: Long) {
        service.executeCrontab(crontabId)
    }

    /**
     * 获取指定定时任务的当前统计信息
     *
     * 此接口用于获取指定定时任务的当前执行统计信息，包括资源数量、下载完成数等
     * 需要用户登录认证才能访问（类级别注解）
     *
     * @param crontabId 定时任务ID，用于指定要获取统计信息的任务
     * @return CrontabCurrentStats 返回定时任务的当前统计信息
     *
     * @api POST /api/crontab/{crontabId}/current
     * @permission 需要登录认证
     * @description 调用CrontabService.getCrontabCurrentStats()方法获取定时任务当前统计信息
     */
    @Api
    @Mapping("/{crontabId}/current", method = [MethodType.POST])
    fun getCrontabCurrentStats(@Path crontabId: Long): CrontabCurrentStats {
        return service.getCrontabCurrentStats(crontabId)
    }


    /**
     * 立即执行指定定时任务的EXIF填充操作
     *
     * 此接口用于立即执行指定定时任务中的EXIF填充操作
     * 需要用户登录认证才能访问（类级别注解）
     *
     * @param crontabId 定时任务ID，用于指定要执行EXIF填充操作的任务
     *
     * @api POST /api/crontab/{crontabId}/fill-exif/executions
     * @permission 需要登录认证
     * @description 调用CrontabService.executeCrontabExifTime()方法立即执行EXIF填充操作
     */
    @Api
    @Mapping("/{crontabId}/fill-exif/executions", method = [MethodType.POST])
    fun executeCrontabExifTime(@Path crontabId: Long) {
        service.executeCrontabExifTime(crontabId)
    }

    /**
     * 立即执行指定定时任务的文件系统时间重写操作
     *
     * 此接口用于立即执行指定定时任务中的文件系统时间重写操作
     * 需要用户登录认证才能访问（类级别注解）
     *
     * @param crontabId 定时任务ID，用于指定要执行文件系统时间重写操作的任务
     *
     * @api POST /api/crontab/{crontabId}/rewrite-fs-time/executions
     * @permission 需要登录认证
     * @description 调用CrontabService.executeCrontabRewriteFileSystemTime()方法立即执行文件系统时间重写操作
     */
    @Api
    @Mapping("/{crontabId}/rewrite-fs-time/executions", method = [MethodType.POST])
    fun executeCrontabRewriteFileSystemTime(@Path crontabId: Long) {
        service.executeCrontabRewriteFileSystemTime(crontabId)
    }

    /**
     * 分页获取指定执行历史的明细记录
     *
     * 此接口用于查看某次定时任务执行过程中产生的资源级明细数据，
     * 例如下载、校验、EXIF 填充等步骤对应的处理结果。
     * 需要用户登录认证才能访问（类级别注解）。
     *
     * @param id 定时任务执行历史 ID，用于指定要查询的那次执行记录
     * @param pageIndex 页码参数，作为接口入参保留
     * @param pageSize 分页大小参数，作为接口入参保留
     * @return Page<CrontabHistoryDetail> 返回该次执行历史对应的明细分页数据
     *
     * @api GET /api/crontab/history/{id}/details
     * @permission 需要登录认证
     * @description 调用 CrontabService.listCrontabHistoryDetails() 获取指定执行历史的明细列表
     */
    @Api
    @Mapping("/history/{id}/details", method = [MethodType.GET])
    fun listCrontabHistoryDetails(
        @Path id: Long,
        @Param pageIndex: Int?,
        @Param pageSize: Int?
    ): Page<@FetchBy("CRONTAB_HISTORY_DETAIL_FETCHER") CrontabHistoryDetail> {
        return service.listCrontabHistoryDetails(id, pageIndex ?: 0, pageSize ?: 10, CRONTAB_HISTORY_DETAIL_FETCHER)
    }

    /**
     * 分页获取指定定时任务的执行历史（按连续 0 资产折叠）
     *
     * 连续的已完成且明细数为 0 的执行记录合并为一个分组返回，
     * 其余记录各自单独成组。
     *
     * @param crontabId 定时任务ID
     * @param pageIndex 页码，默认 0
     * @param pageSize 分页大小，默认 10
     * @return Page<CrontabHistoryGroup> 折叠后的历史分组分页数据
     *
     * @api GET /api/crontab/{crontabId}/histories
     * @permission 需要登录认证
     */
    @Api
    @Mapping("/{crontabId}/histories", method = [MethodType.GET])
    fun listCrontabHistoryGroups(
        @Path crontabId: Long,
        @Param pageIndex: Int?,
        @Param pageSize: Int?
    ): Page<CrontabHistoryGroup> {
        return service.listCrontabHistoryGroups(crontabId, pageIndex ?: 0, pageSize ?: 10)
    }

    companion object {
        private val DEFAULT_CRONTAB = newFetcher(Crontab::class).by {
            allScalarFields()
            accountId()
            account { nickname() }
            albumIds()
            running()
            histories({
                filter { orderBy(table.startTime.desc()) }
                batch(1)
                limit(5)
            }) {
                allScalarFields()
                isCompleted()
                detailsCount()
                failedDetailsCount()
                timelineSnapshot(false)
            }
        }

        val CRONTAB_WITH_ALBUMS_FETCHER = newFetcher(Crontab::class).by {
            allScalarFields()
            accountId()
            albumIds()
            albums { allScalarFields() }
        }

        val CRONTAB_HISTORY_DETAIL_FETCHER = newFetcher(CrontabHistoryDetail::class).by {
            allScalarFields()
            asset {
                album {
                    name()
                }
            }
        }
    }
}

/**
 * 折叠后的定时任务执行历史分组
 *
 * @property historyId 组内最新一次执行的历史 ID
 * @property startTime 组内最早的开始时间
 * @property endTime 组内最晚的结束时间（执行中和中断时均为 null）
 * @property runCount 折叠的执行次数，1 表示未折叠的单条记录
 * @property detailsCount 组内资产明细总数
 * @property failedDetailsCount 组内未完全处理成功的资产明细数
 * @property running 该历史是否仍在当前进程中执行
 */
data class CrontabHistoryGroup(
    val historyId: Long,
    val startTime: Instant,
    val endTime: Instant?,
    val runCount: Long,
    val detailsCount: Long,
    val failedDetailsCount: Long = 0,
    val running: Boolean = false,
)

/**
 * 定时任务当前统计信息
 *
 * @property ts 统计时间戳
 * @property assetCount 资源总数
 * @property downloadCompletedCount 下载完成数
 * @property sha1VerifiedCount SHA1验证完成数
 * @property exifFilledCount EXIF填充完成数
 * @property fsTimeUpdatedCount 文件系统时间更新完成数
 * @property downloadedBytes 本轮已写入文件的 HTTP 响应字节数，含下载中的文件
 * @property bytesPerSecond 最近 5 秒的平均写入速率（字节/秒）
 * @property activeDownloads 当前并发下载数
 * @property historyId 本轮历史 ID，未执行时为空
 * @property jvmMode 当前 JVM 模式（mixed、c1 或 interpreted）
 */
data class CrontabCurrentStats(
    val ts: Instant? = null,
    val assetCount: Long? = null,
    val downloadCompletedCount: Long? = null,
    val sha1VerifiedCount: Long? = null,
    val exifFilledCount: Long? = null,
    val fsTimeUpdatedCount: Long? = null,
    val downloadedBytes: Long = 0,
    val bytesPerSecond: Long = 0,
    val activeDownloads: Int = 0,
    val downloadLimit: Int = 0,
    val adaptiveDownloads: Boolean = false,
    val historyId: Long? = null,
    val jvmMode: String = currentJvmMode(),
)