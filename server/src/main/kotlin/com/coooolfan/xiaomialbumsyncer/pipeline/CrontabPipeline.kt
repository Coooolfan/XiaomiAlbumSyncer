package com.coooolfan.xiaomialbumsyncer.pipeline

import com.coooolfan.xiaomialbumsyncer.controller.SystemConfigController.Companion.NORMAL_SYSTEM_CONFIG
import com.coooolfan.xiaomialbumsyncer.model.AlbumTimeline
import com.coooolfan.xiaomialbumsyncer.model.Crontab
import com.coooolfan.xiaomialbumsyncer.model.CrontabHistory
import com.coooolfan.xiaomialbumsyncer.model.CrontabHistoryDetail
import com.coooolfan.xiaomialbumsyncer.model.CrontabSyncMode
import com.coooolfan.xiaomialbumsyncer.pipeline.stages.DownloadStage
import com.coooolfan.xiaomialbumsyncer.pipeline.stages.ExifProcessingStage
import com.coooolfan.xiaomialbumsyncer.pipeline.stages.FileTimeStage
import com.coooolfan.xiaomialbumsyncer.pipeline.stages.VerificationStage
import com.coooolfan.xiaomialbumsyncer.platform.ugos.UgosStorage
import com.coooolfan.xiaomialbumsyncer.service.AssetService
import com.coooolfan.xiaomialbumsyncer.service.CrontabService
import com.coooolfan.xiaomialbumsyncer.service.NotifyService
import com.coooolfan.xiaomialbumsyncer.service.SystemConfigService
import com.coooolfan.xiaomialbumsyncer.utils.DownloadProgress
import com.coooolfan.xiaomialbumsyncer.utils.stageFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory

/**
 * 计划任务流水线管理器
 */
@Managed
class CrontabPipeline(
    private val storage: UgosStorage,
    private val downloadStage: DownloadStage,
    private val verificationStage: VerificationStage,
    private val exifProcessingStage: ExifProcessingStage,
    private val fileTimeStage: FileTimeStage,
    private val systemConfigService: SystemConfigService,
    private val assetService: AssetService,
    private val media: com.coooolfan.xiaomialbumsyncer.service.CloudMediaService,
    private val crontabService: CrontabService,
    private val notifyService: NotifyService,
) {

    private val log = LoggerFactory.getLogger(CrontabPipeline::class.java)

    private val verificationSlots = Semaphore(4)
    private val fileTimeSlots = Semaphore(8)

    // 从 Crontab 创建一个任务
    suspend fun execute(crontab: Crontab) {
        storage.validate(crontab.config.targetPath.trim(), template = true)
        crontabService.withRunningHistory(crontab) { history, progress ->
            executeHistory(crontab, history, progress)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun executeHistory(crontab: Crontab, crontabHistory: CrontabHistory, progress: DownloadProgress) {
        // 对资产的刷新操作作为独立步骤执行，不混入后续的并发流，避免状态管理复杂化
        when (crontab.syncMode) {
            CrontabSyncMode.CURSOR -> {
                // 基线为本任务最近一次已提交的游标，按来源读取后续变化记录
                val syncCursors = crontabService.getSyncCursorsHistory(crontabHistory)
                if (media.isICloud(crontab.accountId))
                    assetService.refreshICloudAssetsByCursor(crontab, crontabHistory, syncCursors)
                else assetService.refreshAssetsBySyncTag(crontab, crontabHistory, syncCursors)
            }

            CrontabSyncMode.TIMELINE -> {
                require(!media.isICloud(crontab.accountId)) { "iCloud 不支持时间线同步，请选择全量或位点增量" }
                // 对 crontab.albums 进行同步操作, 重新刷新这些相册的所有 Asset 取到上次的 CrontabHistory 的 timelineSnapshot
                val albumTimelinesHistory = crontabService.getAlbumTimelinesHistory(crontabHistory)

                // 仅在上次有记录且相册列表未变更的情况下，才使用时间线对比模式
                // 理论上相册列表变动不影响逻辑正确，但是会导致实际发起的查询大于请求完整刷新模式，所以还是要求相册列表一致
                val timelineDiffUsable = checkTimelineDiffUsable(crontab, albumTimelinesHistory)
                if (timelineDiffUsable != null) {
                    log.warn("时间线对比模式不可用，原因：$timelineDiffUsable，将使用完整刷新模式")
                    assetService.refreshAssetsFull(crontab, crontabHistory, captureTimelineSnapshot = true)
                } else {
                    log.info("时间线对比模式可用，仅对有变更的日期进行刷新")
                    assetService.refreshAssetsByDiffTimeline(crontab, crontabHistory, albumTimelinesHistory)
                }
            }

            CrontabSyncMode.FULL -> assetService.refreshAssetsFull(crontab, crontabHistory)
        }

        // 标记元数据枚举完成。
        crontabService.finishCrontabHistoryFetchedAllAssets(crontabHistory)

        val systemConfig = systemConfigService.getConfig(NORMAL_SYSTEM_CONFIG)

        var total = 0
        var success = 0
        var pipeline: Flow<CrontabHistoryDetail> = channelFlow {
            var lastId = 0L
            val pageSize = crontab.config.fetchFromDbSize.coerceIn(1, 20)

            while (true) {
                // 1. 查询需要下载的资产(已经从远程同步好了本地数据库中的资产)
                val assets = assetService.getAssetsUndownloadByCrontab(
                    crontabHistory.crontab,
                    pageSize,
                    lastId
                )

                if (assets.isEmpty()) break
                lastId = assets.last().id
                val details = assets.map { CrontabHistoryDetail.init(crontabHistory, it) }
                crontabService.insertCrontabHistoryDetails(details).forEach { send(it) }
                if (assets.size < pageSize) break
            }
        }.onEach {
            total++
        }.processStage("下载", progress.budget.workers) { context ->
            downloadStage.process(context, progress) { storage.validate(context.filePath) }
        }

        // init 已将关闭功能对应的完成标记设为 true，无需再让每个资产穿过空的并发阶段。
        if (crontab.config.checkSha1) {
            pipeline = pipeline.processStage("校验", crontab.config.verifiers) { context ->
                if (storage.isUgos) verificationSlots.withPermit { verificationStage.process(context) }
                else verificationStage.process(context)
            }
        }
        if (crontab.config.rewriteExifTime) {
            val workers = crontab.config.exifProcessors
            pipeline = pipeline.processStage("EXIF", if (storage.isUgos) minOf(workers, 2) else workers) { context ->
                exifProcessingStage.process(context, systemConfig)
            }
        }
        if (crontab.config.rewriteFileSystemTime) {
            pipeline = pipeline.processStage("文件时间", crontab.config.fileTimeWorkers) { context ->
                if (storage.isUgos) fileTimeSlots.withPermit { fileTimeStage.process(context) }
                else fileTimeStage.process(context)
            }
        }

        pipeline.onEach { context ->
            success++
            log.info("资产 {} 处理完成", context.asset.id)
        }.collect()

        crontabService.finishCrontabHistory(crontabHistory)

        // 异步发送通知
        if (crontab.config.notify)
            CoroutineScope(Dispatchers.IO).launch { notifyService.send(crontab, success, total) }

        log.info("Crontab {} 的流水线执行完毕, 成功 {}/{}", crontab.id, success, total)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Flow<CrontabHistoryDetail>.processStage(
        stage: String,
        concurrency: Int,
        process: suspend (CrontabHistoryDetail) -> CrontabHistoryDetail,
    ): Flow<CrontabHistoryDetail> {
        require(concurrency > 0) { "$stage 阶段并发数必须大于 0" }
        if (concurrency == 1) {
            return transform { context ->
                processStageContext(stage, context, process)?.let { emit(it) }
            }
        }
        return flatMapMerge(concurrency) { context ->
            flow {
                processStageContext(stage, context, process)?.let { emit(it) }
            }
        }
    }

    private suspend fun processStageContext(
        stage: String,
        context: CrontabHistoryDetail,
        process: suspend (CrontabHistoryDetail) -> CrontabHistoryDetail,
    ): CrontabHistoryDetail? = try {
        storage.validate(context.filePath)
        process(context)
    } catch (err: Throwable) {
        // Flow.catch 不处理协程取消；串行快路径也保持相同语义。
        currentCoroutineContext().ensureActive()
        saveAndLogErr(stage, context, err)
        null
    }

    private fun saveAndLogErr(stageStr: String, context: CrontabHistoryDetail, err: Throwable) {
        val errMsg = stageFailure(stageStr, err)
        log.error("资产 {} 的{}，跳过后续处理", context.asset.id, errMsg)
        try {
            crontabService.updateDetailMessage(context.id, errMsg)
        } catch (persistError: Exception) {
            log.error("记录资产 {} 的失败信息时发生异常（{}），流水线将继续处理其他资产", context.asset.id, persistError.javaClass.simpleName)
        }
    }


    private fun checkTimelineDiffUsable(crontab: Crontab, albumTimelinesHistory: Map<Long, AlbumTimeline>): String? {
        if (albumTimelinesHistory.isEmpty()) {
            return "该任务的最新执行记录无可用于对比的时间线数据"
        }

        val crontabAlbumRemoteIds = crontab.albums.mapTo(mutableSetOf()) { it.remoteKey.toLong() }
        if (crontabAlbumRemoteIds.contains(-1L)) {
            return "\"录音\"不支持时间线对比"
        }
        if (albumTimelinesHistory.keys != crontabAlbumRemoteIds) {
            return "相册列表有变更"
        }
        return null
    }
}
