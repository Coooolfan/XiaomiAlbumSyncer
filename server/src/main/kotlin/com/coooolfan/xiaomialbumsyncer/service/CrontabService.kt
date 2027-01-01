package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.config.TaskScheduler
import com.coooolfan.xiaomialbumsyncer.controller.CrontabController.Companion.CRONTAB_WITH_ALBUMS_FETCHER
import com.coooolfan.xiaomialbumsyncer.controller.CrontabCurrentStats
import com.coooolfan.xiaomialbumsyncer.controller.CrontabHistoryGroup
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.model.dto.CrontabCreateInput
import com.coooolfan.xiaomialbumsyncer.model.dto.CrontabUpdateInput
import com.coooolfan.xiaomialbumsyncer.platform.ugos.UgosStorage
import com.coooolfan.xiaomialbumsyncer.utils.DownloadBudget
import com.coooolfan.xiaomialbumsyncer.utils.DownloadProgress
import com.coooolfan.xiaomialbumsyncer.utils.queryFailedDetailsCountByHistoryIds
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.MiPushManager
import java.time.Instant
import java.time.ZoneId
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import org.babyfish.jimmer.Page
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.fetcher.Fetcher
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.*
import org.babyfish.jimmer.sql.kt.ast.query.baseTableSymbol
import org.babyfish.jimmer.sql.kt.fetcher.newFetcher
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory

@Managed
class CrontabService(private val sql: KSqlClient, private val storage: UgosStorage) {

    // 避免一下循环依赖
    @Inject
    private lateinit var taskScheduler: TaskScheduler

    @Inject
    private lateinit var miPushManager: MiPushManager

    internal var onRefreshSchedulers: (reloadJobs: Boolean, reconcilePush: Boolean) -> Unit =
        { reloadJobs, reconcilePush ->
            if (reloadJobs) taskScheduler.initJobs()
            if (reconcilePush) miPushManager.reconcile()
        }

    private val log = LoggerFactory.getLogger(this.javaClass)

    fun createCrontab(input: CrontabCreateInput, fetcher: Fetcher<Crontab>): Crontab {
        val provider = sql.findById(ProviderAccount::class, input.accountId)?.provider
            ?: throw IllegalArgumentException("账号不存在: ${input.accountId}")
        validateCrontabOptions(provider, input.syncMode, input.config)
        val execute = sql.saveCommand(input, SaveMode.INSERT_ONLY).execute(fetcher)
        refreshSchedulers()
        return execute.modifiedEntity
    }

    private fun validateCrontabOptions(provider: CloudProvider, mode: CrontabSyncMode, config: CrontabConfig) {
        storage.validate(config.targetPath.trim(), template = true)
        require(mode != CrontabSyncMode.TIMELINE || provider != CloudProvider.ICLOUD) {
            "iCloud 不支持时间线同步，请选择全量或位点增量"
        }
        require(!config.subscribeCloudEvents || (provider == CloudProvider.XIAOMI && mode == CrontabSyncMode.CURSOR)) {
            "云端事件触发仅支持小米云账号的位点增量模式"
        }
    }

    private fun refreshSchedulers(reloadJobs: Boolean = true, reconcilePush: Boolean = true) {
        onRefreshSchedulers(reloadJobs, reconcilePush)
    }

    fun queryCrontab(fetcher: Fetcher<Crontab>): List<Crontab> {
        return sql.executeQuery(Crontab::class) {
            select(table.fetch(fetcher))
        }
    }

    fun deleteCrontab(id: Long) {
        sql.executeDelete(Crontab::class) {
            where(table.id eq id)
        }
        refreshSchedulers()
    }

    fun clearCrontabHistory(crontabId: Long) {
        sql.executeDelete(CrontabHistory::class) {
            where(table.crontabId eq crontabId)
        }
    }

    fun isCrontabRunning(crontabId: Long): Boolean = taskScheduler.checkIsRunning(crontabId)

    private class ActiveHistory(val id: Long, val downloads: DownloadProgress)
    private val activeHistories = ConcurrentHashMap<Long, CompletableFuture<ActiveHistory?>>()

    // 调度器的运行标记覆盖了历史创建之前和结束之后的时间，不能据此推断哪条历史在执行。
    internal suspend fun withRunningHistory(crontab: Crontab, process: suspend (CrontabHistory, DownloadProgress) -> Unit) {
        val registration = CompletableFuture<ActiveHistory?>()
        check(activeHistories.putIfAbsent(crontab.id, registration) == null) { "本任务已有执行中的历史" }
        try {
            val history = createCrontabHistory(crontab)
            val config = crontab.config
            val budget = if (storage.isUgos) DownloadBudget(config.adaptiveDownloads, config.downloaders)
            else DownloadBudget(false, config.downloaders, shared = null)
            val run = ActiveHistory(history.id, DownloadProgress(budget))
            registration.complete(run)
            process(history, run.downloads)
        } finally {
            activeHistories.remove(crontab.id, registration)
            registration.complete(null) // 创建失败时释放等待历史 ID 的查询
        }
    }

    fun getCrontabCurrentStats(crontabId: Long): CrontabCurrentStats {
        val registration = activeHistories[crontabId] ?: return CrontabCurrentStats()
        val run = registration.getNow(null) ?: return CrontabCurrentStats()
        val fetched = sql.createQuery(CrontabHistory::class) {
            where(table.id eq run.id)
            where(table.crontabId eq crontabId)
            where(table.endTime.isNull())
            select(table.fetchedAllAssets)
        }.execute().firstOrNull() ?: return CrontabCurrentStats()

        // 以同一份快照累计各阶段的完成数，后续阶段必须满足所有前置条件。
        val counts = if (!fetched) null else sql.executeQuery(CrontabHistoryDetail::class) {
            where(table.crontabHistoryId eq run.id)
            val d = table.downloadCompleted
            val s = table.sha1Verified
            val e = table.exifFilled
            select(
                count(table),
                sql(Long::class, "count(case when %e then 1 end)", d),
                sql(Long::class, "count(case when %e and %e then 1 end)", d, s),
                sql(Long::class, "count(case when %e and %e and %e then 1 end)", d, s, e),
                sql(Long::class, "count(case when %e and %e and %e and %e then 1 end)", d, s, e, table.fsTimeUpdated),
            )
        }.single()
        val progress = run.downloads.snapshot()
        if (activeHistories[crontabId] !== registration) return CrontabCurrentStats()
        return CrontabCurrentStats(
            ts = Instant.now(),
            assetCount = counts?._1,
            downloadCompletedCount = counts?._2,
            sha1VerifiedCount = counts?._3,
            exifFilledCount = counts?._4,
            fsTimeUpdatedCount = counts?._5,
            downloadedBytes = progress.downloadedBytes,
            bytesPerSecond = progress.bytesPerSecond,
            activeDownloads = progress.activeDownloads,
            downloadLimit = run.downloads.budget.limit,
            adaptiveDownloads = run.downloads.budget.adaptive,
            historyId = run.id,
        )
    }


    fun updateCrontab(crontabId: Long, input: CrontabUpdateInput, fetcher: Fetcher<Crontab>): Crontab {
        if (input.syncMode != null || input.config != null) {
            val existing = sql.findById(CRONTAB_VALIDATION_FETCHER, crontabId)
                ?: throw IllegalArgumentException("定时任务不存在")
            validateCrontabOptions(
                existing.account.provider,
                input.syncMode ?: existing.syncMode,
                input.config ?: existing.config,
            )
        }
        val execute = sql.saveCommand(input.toEntity { id = crontabId }, SaveMode.UPDATE_ONLY).execute(fetcher)
        val reloadJobs = input.enabled != null || input.syncMode != null || input.config != null ||
            input.name != null || input.albumIds != null
        val reconcilePush = input.enabled != null || input.syncMode != null || input.config != null
        refreshSchedulers(reloadJobs = reloadJobs, reconcilePush = reconcilePush)
        return execute.modifiedEntity
    }

    fun executeCrontab(crontabId: Long) {
        val crontab =
            sql.findById(
                CRONTAB_WITH_ALBUMS_FETCHER,
                crontabId
            ) ?: throw IllegalArgumentException("定时任务不存在: $crontabId")

        taskScheduler.executeCrontab(crontab, true)
    }

    fun createCrontabHistory(crontab: Crontab): CrontabHistory {
        val crontabHistoryId = sql.saveCommand(CrontabHistory {
            crontabId = crontab.id
            startTime = Instant.now()
        }, SaveMode.INSERT_ONLY).execute().modifiedEntity.id

        return sql.findOneById(
            newFetcher(CrontabHistory::class).by {
                allScalarFields()
                crontab {
                    allScalarFields()
                    accountId()
                    albumIds()
                }
            },
            crontabHistoryId,
        )
    }

    fun getAlbumTimelinesHistory(history: CrontabHistory): Map<Long, AlbumTimeline> {
        return sql.createQuery(CrontabHistory::class) {
            orderBy(table.startTime.desc())
            where(table.crontabId eq history.crontab.id)
            where(table.id ne history.id)
            where(table.endTime ne null)
            where(table.timelineSnapshot ne null)
            select(table.timelineSnapshot)
        }.limit(1).execute().firstOrNull() ?: emptyMap()
    }

    /**
     * 位点同步模式的基线：取本任务最近一次含位点的历史。
     * 与时间线模式不同，此处不过滤 endTime——崩溃任务的位点即恢复点，实现断点续拉
     */
    fun getSyncCursorsHistory(history: CrontabHistory): Map<String, String> {
        return sql.createQuery(CrontabHistory::class) {
            orderBy(table.startTime.desc())
            where(table.crontabId eq history.crontab.id)
            where(table.id ne history.id)
            where(table.syncCursors ne null)
            select(table.syncCursors)
        }.limit(1).execute().firstOrNull() ?: emptyMap()
    }

    fun insertCrontabHistoryDetails(details: List<CrontabHistoryDetail>): List<CrontabHistoryDetail> {
        if (details.isEmpty()) return emptyList()
        val records = details.map { origin ->
            CrontabHistoryDetail(origin) {
                // 原对象已带有关联图，仅重设相同的 ID 不会卸载已加载的相册等字段。
                crontabHistory = CrontabHistory { id = origin.crontabHistory.id }
                asset = Asset { id = origin.asset.id }
            }
        }
        // 只在小批量写入期间持有事务，不跨越下载、文件操作或协程挂起点。
        return sql.transaction {
            val saved = sql.saveEntitiesCommand(records, SaveMode.INSERT_ONLY).execute().items
            check(saved.size == details.size) { "未能写入全部历史明细" }
            details.mapIndexed { index, detail ->
                val row = saved[index].modifiedEntity
                check(row.asset.id == detail.asset.id && row.crontabHistory.id == detail.crontabHistory.id)
                CrontabHistoryDetail(detail) { id = row.id }
            }
        }
    }

    fun finishCrontabHistoryFetchedAllAssets(crontabHistory: CrontabHistory) {
        sql.executeUpdate(CrontabHistory::class) {
            set(table.fetchedAllAssets, true)
            where(table.id eq crontabHistory.id)
        }
    }

    fun finishCrontabHistory(crontabHistory: CrontabHistory) {
        sql.executeUpdate(CrontabHistory::class) {
            set(table.endTime, Instant.now())
            where(table.id eq crontabHistory.id)
        }
    }

    fun executeCrontabExifTime(crontabId: Long) {
        val systemConfig = sql.findById(SystemConfig::class, 0)
            ?: throw IllegalStateException("System is not initialized")

        val crontab =
            sql.findById(
                CRONTAB_WITH_ALBUMS_FETCHER,
                crontabId
            ) ?: throw IllegalArgumentException("定时任务不存在: $crontabId")

        if (!crontab.config.rewriteExifTime) {
            throw IllegalArgumentException("定时任务未启用重写Exif时间选项: $crontabId")
        }

        val timeZone = try {
            TimeZone.getTimeZone(ZoneId.of(crontab.config.rewriteExifTimeZone))
        } catch (e: Exception) {
            log.error("解析时区失败，填充 EXIF 时间操作将被取消，时区字符串：${crontab.config.rewriteExifTimeZone}")
            throw IllegalArgumentException(
                "解析时区失败，填充 EXIF 时间操作将被取消，时区字符串：${crontab.config.rewriteExifTimeZone}",
                e
            )
        }

        val targets = fetchPatchTargets(crontab.id)

        taskScheduler.executeCrontabExifTime(true, targets, systemConfig, timeZone)
    }

    fun executeCrontabRewriteFileSystemTime(crontabId: Long) {
        val crontab =
            sql.findById(
                CRONTAB_WITH_ALBUMS_FETCHER,
                crontabId
            ) ?: throw IllegalArgumentException("定时任务不存在: $crontabId")

        if (!crontab.config.rewriteFileSystemTime) {
            throw IllegalArgumentException("定时任务未启用重写文件系统时间选项: $crontabId")
        }

        val targets = fetchPatchTargets(crontab.id)

        taskScheduler.executeCrontabRewriteFileSystemTime(true, targets)
    }

    fun listCrontabHistoryDetails(
        historyId: Long,
        pageIndex: Int,
        pageSize: Int,
        fetcher: Fetcher<CrontabHistoryDetail>
    ): Page<CrontabHistoryDetail> {
        return sql.createQuery(CrontabHistoryDetail::class) {
            where(table.crontabHistoryId eq historyId)
            select(table.fetch(fetcher))
        }.fetchPage(pageIndex, pageSize)
    }

    /**
     * 分页获取定时任务的执行历史，按“连续 0 资产”折叠。
     *
     * 连续的已完成且资产明细数为 0 的执行记录会合并为一个分组，
     * 其余记录（有资产/进行中）各自单独成组。
     */
    fun listCrontabHistoryGroups(
        crontabId: Long,
        pageIndex: Int,
        pageSize: Int
    ): Page<CrontabHistoryGroup> {
        // L1: id, startTime, endTime, detailsCount（@Transient 不是列，用 count 子查询代替）
        val src = baseTableSymbol {
            sql.createBaseQuery(CrontabHistory::class) {
                where(table.crontabId eq crontabId)
                selections
                    .add(table.id)
                    .add(table.startTime)
                    .add(table.endTime)
                    .add(
                        subQuery(CrontabHistoryDetail::class) {
                            where(table.crontabHistoryId eq parentTable.id)
                            select(count(table))
                        }
                    )
            }
        }
        // L2: + foldable, prevFoldable（窗口函数不能嵌套，LAG 需要物化一层）
        val marked = baseTableSymbol {
            sql.createBaseQuery(src) {
                selections
                    .add(table._1)
                    .add(table._2)
                    .add(table._3)
                    .add(table._4)
                    .add(
                        sql(
                            Int::class,
                            "case when %e is not null and %e = 0 then 1 else 0 end",
                            table._3, table._4
                        )
                    )
                    .add(
                        sqlNullable(
                            Int::class,
                            "lag(case when %e is not null and %e = 0 then 1 else 0 end) over(order by %e desc)",
                            table._3, table._4, table._2
                        )
                    )
            }
        }
        // L3: + 组号（非折叠行或前一行非折叠时开启新组）
        val grouped = baseTableSymbol {
            sql.createBaseQuery(marked) {
                selections
                    .add(table._1)
                    .add(table._2)
                    .add(table._3)
                    .add(table._4)
                    .add(
                        sql(
                            Long::class,
                            "sum(case when %e = 0 or %e is null or %e = 0 then 1 else 0 end) over(order by %e desc rows unbounded preceding)",
                            table._5, table._6, table._6, table._2
                        )
                    )
            }
        }
        val page = sql.createQuery(grouped) {
            orderBy(table._5.asc())
            groupBy(table._5)
            select(
                max(table._1),
                min(table._2),
                max(table._3),
                count(table._1),
                sum(table._4),
            )
        }.fetchPage(pageIndex, pageSize)
        val nonEmptyHistoryIds = page.rows
            .filter { it._4 == 1L && (it._5 ?: 0L) > 0L }
            .mapNotNull { it._1 }
        val failedCounts = queryFailedDetailsCountByHistoryIds(sql, nonEmptyHistoryIds)
        // INSERT 已可见但历史实体仍在加载时，等本任务登记确切 ID，不按时间猜测。
        val runningId = if (page.rows.any { it._3 == null }) activeHistories[crontabId]?.join()?.id else null
        return Page(
            page.rows.map {
                val historyId = it._1 ?: 0
                CrontabHistoryGroup(
                    historyId = historyId,
                    startTime = it._2 ?: Instant.EPOCH,
                    endTime = it._3,
                    runCount = it._4,
                    detailsCount = it._5 ?: 0,
                    failedDetailsCount = failedCounts[historyId] ?: 0L,
                    running = it._3 == null && historyId == runningId,
                )
            },
            page.totalRowCount,
            page.totalPageCount
        )
    }

    fun updateDetailMessage(detailId: Long, message: String) {
        sql.executeUpdate(CrontabHistoryDetail::class) {
            set(table.message, message)
            where(table.id eq detailId)
        }
    }

    internal fun fetchPatchTargets(crontabId: Long): PatchTargets = PatchTargets.create(sql, crontabId, storage)

    companion object {
        private val CRONTAB_VALIDATION_FETCHER = newFetcher(Crontab::class).by {
            syncMode()
            config()
            account {
                provider()
            }
        }
    }
}
