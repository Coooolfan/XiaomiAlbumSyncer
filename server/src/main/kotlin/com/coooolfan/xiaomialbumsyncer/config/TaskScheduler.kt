package com.coooolfan.xiaomialbumsyncer.config

import com.coooolfan.xiaomialbumsyncer.controller.CrontabController.Companion.CRONTAB_WITH_ALBUMS_FETCHER
import com.coooolfan.xiaomialbumsyncer.model.Asset
import com.coooolfan.xiaomialbumsyncer.service.PatchTargets
import com.coooolfan.xiaomialbumsyncer.model.Crontab
import com.coooolfan.xiaomialbumsyncer.model.SystemConfig
import com.coooolfan.xiaomialbumsyncer.model.enabled
import com.coooolfan.xiaomialbumsyncer.pipeline.CrontabPipeline
import com.coooolfan.xiaomialbumsyncer.service.NotifyService
import com.coooolfan.xiaomialbumsyncer.service.SystemConfigService.Companion.CONFIG_ID
import com.coooolfan.xiaomialbumsyncer.utils.SingleStagePatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.annotation.Init
import org.noear.solon.annotation.Managed
import org.noear.solon.scheduling.annotation.Scheduled
import org.noear.solon.scheduling.scheduled.manager.IJobManager
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.text.ParseException
import java.util.*
import java.util.concurrent.Executor

@Managed
class TaskScheduler(
    private val jobManager: IJobManager,
    private val sql: KSqlClient,
    private val singleStagePatch: SingleStagePatch,
    private val pipeline: CrontabPipeline,
    private val notifyService: NotifyService,
    private val thread: Executor
) {

    private val log = LoggerFactory.getLogger(this.javaClass)
    private val runningCrontabs: MutableSet<Long> = Collections.synchronizedSet(mutableSetOf())
    private val pendingCloudReruns: MutableSet<Long> = Collections.synchronizedSet(mutableSetOf())

    @Volatile
    private var cloudRerunHandler: ((Long) -> Unit)? = null

    fun setCloudRerunHandler(handler: ((Long) -> Unit)?) {
        cloudRerunHandler = handler
    }

    /** 初始化并注册所有启用的定时任务
     * 该方法在应用启动时执行一次，也可以重复调用以重新载入所有任务
     *
     * 如果某个任务的 cron 表达式无效，则该任务不会被注册，且会在日志中记录错误
     */
    @Init
    @Synchronized
    fun initJobs() {
        val crontabs = sql.executeQuery(Crontab::class) {
            where(table.enabled eq true)
            select(table.fetch(CRONTAB_WITH_ALBUMS_FETCHER))
        }
        val registeredJobs = mutableListOf<Crontab>()

        // 取不可变快照，避免并发修改
        jobManager.jobGetAll().keys.toList().forEach { jobManager.jobRemove(it) }

        for (crontab in crontabs)
            try {
                jobManager.jobAdd(
                    "${crontab.id}:${crontab.name}",
                    Scheduled(cron = crontab.config.expression, zone = crontab.config.timeZone)
                ) {
                    executeCrontab(crontab)
                }
                registeredJobs.add(crontab)
            } catch (e: IllegalArgumentException) {
                if (e.cause is ParseException)
                    log.error(
                        "定时任务[${crontab.id}:${crontab.name}]的 cron 表达式解析失败，该任务的注册被跳过，描述: ${e.message}. ${e.cause?.message}"
                    )
                else
                    throw e
            }


        log.info("载入定时任务完成，共注册 ${registeredJobs.size} 个任务")

        val dailySummaryNotifyConfig = sql.findById(SystemConfig::class, CONFIG_ID)?.notifyConfig ?: return
        if (dailySummaryNotifyConfig.dailySummaryBody.isNullOrBlank()) return
        val summaryCron = dailySummaryNotifyConfig.dailySummaryCron?.trim()
        val summaryZone = dailySummaryNotifyConfig.dailySummaryTimeZone?.trim()
        if (summaryCron.isNullOrBlank() || summaryZone.isNullOrBlank()) {
            log.error("日报通知配置不完整：dailySummaryCron 和 dailySummaryTimeZone 均不能为空，已跳过注册")
            return
        }

        try {
            jobManager.jobAdd(
                "daily-summary-notify",
                Scheduled(cron = summaryCron, zone = summaryZone)
            ) {
                notifyService.sendDailySummary()
            }
            log.info("日报通知定时任务已注册，cron={}, zone={}", summaryCron, summaryZone)
        } catch (e: IllegalArgumentException) {
            if (e.cause is ParseException)
                log.error("日报通知的 cron 表达式解析失败，已跳过注册，描述: ${e.message}. ${e.cause?.message}")
            else
                throw e
        }

    }

    fun checkIsRunning(crontabId: Long): Boolean {
        return runningCrontabs.contains(crontabId)
    }

    /** 立即执行某个定时任务
     * @param crontab 要执行的定时任务实体
     * @param async 是否异步执行，默认 true。若为 false，则在当前线程中执行该任务，阻塞，直到任务完成才返回
     */
    fun executeCrontab(crontab: Crontab, async: Boolean = true) {
        if (async) {
            thread.execute { executeWithGuard(crontab, rerunIfBusy = false) }
        } else {
            executeWithGuard(crontab, rerunIfBusy = false)
        }
    }

    /**
     * 触发执行并在任务运行中时登记待补跑，供云端事件推送等异步触发源调用。
     */
    fun triggerOrScheduleRerun(crontab: Crontab) {
        thread.execute { executeWithGuard(crontab, rerunIfBusy = true) }
    }

    private fun executeWithGuard(crontab: Crontab, rerunIfBusy: Boolean) {
        if (!runningCrontabs.add(crontab.id)) {
            if (rerunIfBusy) {
                pendingCloudReruns.add(crontab.id)
                log.info("定时任务[{}:{}]正在运行中，已登记待本轮结束后补跑", crontab.id, crontab.name)
            } else {
                log.warn("定时任务[{}:{}]正在运行中，跳过本次执行", crontab.id, crontab.name)
            }
            return
        }
        try {
            runBlocking(Dispatchers.IO) {
                pipeline.execute(crontab)
            }
        } finally {
            runningCrontabs.remove(crontab.id)
            if (pendingCloudReruns.remove(crontab.id)) {
                log.info("定时任务[{}:{}]本轮执行完成，触发挂起的补检", crontab.id, crontab.name)
                cloudRerunHandler?.invoke(crontab.id)
            }
        }
    }

    fun executeCrontabExifTime(
        async: Boolean = true, targets: PatchTargets,
        systemConfig: SystemConfig, timeZone: TimeZone
    ) = runPatch(async, targets) { singleStagePatch.fillExifTime(it, systemConfig, timeZone) }

    fun executeCrontabRewriteFileSystemTime(async: Boolean = true, targets: PatchTargets) =
        runPatch(async, targets, singleStagePatch::rewriteFileSystemTime)

    private fun runPatch(async: Boolean, targets: PatchTargets, action: (Map<Path, Asset>) -> Unit) {
        if (!async) return targets.use { it.forEachBatch(action) }
        try {
            thread.execute {
                try {
                    targets.use { it.forEachBatch(action) }
                } catch (error: Exception) {
                    log.error("读取补写明细失败", error)
                }
            }
        } catch (error: Throwable) {
            targets.close()
            throw error
        }
    }

}
