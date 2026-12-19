package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import com.coooolfan.xiaomialbumsyncer.config.TaskScheduler
import com.coooolfan.xiaomialbumsyncer.config.XiaomiApiProperties
import com.coooolfan.xiaomialbumsyncer.controller.CrontabController.Companion.CRONTAB_WITH_ALBUMS_FETCHER
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.utils.isAudioAlbum
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.desc
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.babyfish.jimmer.sql.kt.ast.expression.ne
import org.noear.solon.annotation.Destroy
import org.noear.solon.annotation.Init
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import javax.net.ssl.SSLSocketFactory

/**
 * 小米云实时事件推送管理器。
 *
 * 按小米账号复用一条 MiPush TLS 长连接，收到相册水位推进后做防抖合并，
 * 再对启用了云端事件触发的位点增量任务执行 album/full 预检并触发同步。
 */
@Managed
class MiPushManager(
    private val sql: KSqlClient,
    private val tokenManager: TokenManager,
    private val xiaoMiApi: XiaoMiApi,
    private val apiProperties: XiaomiApiProperties,
    private val taskScheduler: TaskScheduler,
) {
    private val log = LoggerFactory.getLogger(MiPushManager::class.java)

    private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { r ->
        Thread(r, "mipush-scheduler").apply { isDaemon = true }
    }

    private val clients = ConcurrentHashMap<Long, MiPushClient>()
    private val lastWatermarks = ConcurrentHashMap<Long, Long>()
    private val debounceTasks = ConcurrentHashMap<Long, ScheduledFuture<*>>()
    private val pendingLiveEvent = ConcurrentHashMap<Long, AtomicBoolean>()

    @Init
    fun init() {
        taskScheduler.setCloudRerunHandler(::scheduleFollowUpCheck)
        reconcile()
    }

    /**
     * 按当前数据库中的启停任务与账号状态对账 MiPush 连接集合。
     *
     * @param forceReconnectAccountId 若指定账号仍在监听集合内，强制重建其连接（如更新 passToken 后恢复连接）
     */
    @Synchronized
    fun reconcile(forceReconnectAccountId: Long? = null) {
        if (!apiProperties.isPushEnabled()) {
            stopAllClients()
            log.debug("当前配置未启用 MiPush 长连接 (api={}, pushHost={})", apiProperties.baseUrl, apiProperties.pushHost)
            return
        }

        val desiredAccountIds = findSubscribedXiaomiAccountIds()

        // 停止不再需要监听的账号连接
        val toRemove = clients.keys.filter { it !in desiredAccountIds }
        for (accountId in toRemove) {
            stopClient(accountId)
            log.info("账号 {} 已无启用的云端事件触发任务，关闭 MiPush 长连接", accountId)
        }

        // 若指定账号更新了凭据，重启其连接以立即使用新 passToken
        if (forceReconnectAccountId != null && forceReconnectAccountId in desiredAccountIds) {
            stopClient(forceReconnectAccountId)
            log.info("账号 {} 凭据已变更，重建 MiPush 长连接", forceReconnectAccountId)
        }

        val socketFactory: SocketFactory = if (apiProperties.pushTls) {
            SSLSocketFactory.getDefault()
        } else {
            SocketFactory.getDefault()
        }

        // 启动新增需要监听的账号连接
        for (accountId in desiredAccountIds) {
            if (clients.containsKey(accountId)) continue
            val client = MiPushClient(
                accountId = accountId,
                authProvider = { forceRefresh -> tokenManager.getMiPushAuth(accountId, forceRefresh) },
                scheduler = scheduler,
                onGalleryWatermark = { watermark, isSnapshot ->
                    onGalleryWatermark(accountId, watermark, isSnapshot)
                },
                host = apiProperties.pushHost,
                port = apiProperties.pushPort,
                socketFactory = socketFactory,
            )
            clients[accountId] = client
            client.start()
        }
    }

    /**
     * 运行中收到推送事件后的补检入口：在任务结束后异步重新做一次 album/full 预检并按需补跑。
     */
    fun scheduleFollowUpCheck(crontabId: Long) {
        scheduler.schedule(
            {
                try {
                    val crontab = sql.findById(CRONTAB_WITH_ALBUMS_FETCHER, crontabId) ?: return@schedule
                    if (!crontab.enabled || crontab.syncMode != CrontabSyncMode.CURSOR || !crontab.config.subscribeCloudEvents) {
                        return@schedule
                    }
                    val account = sql.findById(ProviderAccount::class, crontab.accountId) ?: return@schedule
                    if (account.provider != CloudProvider.XIAOMI) return@schedule

                    val snapshot = xiaoMiApi.fetchAlbumSyncSnapshot(crontab.accountId).associateBy { it.albumId }
                    evaluateAndTriggerCrontab(crontab, snapshot, snapshotOnly = false)
                } catch (e: Exception) {
                    log.warn("任务 {} 的云端事件补检失败: {}", crontabId, e.message)
                }
            },
            FOLLOW_UP_DELAY_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    @Destroy
    @Synchronized
    fun shutdown() {
        taskScheduler.setCloudRerunHandler(null)
        stopAllClients()
        scheduler.shutdownNow()
    }

    private fun onGalleryWatermark(accountId: Long, watermark: Long, isSnapshot: Boolean) {
        var shouldSchedule = false
        var previousWatermark: Long? = null
        lastWatermarks.compute(accountId) { _, prev ->
            previousWatermark = prev
            if (prev == null || watermark > prev) {
                shouldSchedule = true
                watermark
            } else {
                prev
            }
        }
        if (!shouldSchedule) {
            log.debug("账号 {} 收到未前进的相册水位 {} (当前={})，忽略", accountId, watermark, previousWatermark)
            return
        }

        val liveFlag = pendingLiveEvent.computeIfAbsent(accountId) { AtomicBoolean(false) }
        if (!isSnapshot) {
            liveFlag.set(true)
        }

        val debounceDelayMs = apiProperties.pushDebounceMs.coerceAtLeast(0L)
        log.info(
            "账号 {} 收到相册水位变更 ({} -> {}, snapshot={})，将在 {}ms 后执行预检",
            accountId,
            previousWatermark ?: "-",
            watermark,
            isSnapshot,
            debounceDelayMs,
        )
        // 防抖合并短时间内连续到达的多次推送（例如连拍或批量删图）
        val nextTask = scheduler.schedule(
            {
                debounceTasks.remove(accountId)
                val hasLive = liveFlag.getAndSet(false)
                handleDebouncedPush(accountId, snapshotOnly = !hasLive)
            },
            debounceDelayMs,
            TimeUnit.MILLISECONDS,
        )
        debounceTasks.put(accountId, nextTask)?.cancel(false)
    }

    private fun handleDebouncedPush(accountId: Long, snapshotOnly: Boolean) {
        try {
            val crontabs = sql.executeQuery(Crontab::class) {
                where(table.enabled eq true)
                where(table.syncMode eq CrontabSyncMode.CURSOR)
                where(table.accountId eq accountId)
                select(table.fetch(CRONTAB_WITH_ALBUMS_FETCHER))
            }.filter { it.config.subscribeCloudEvents }

            if (crontabs.isEmpty()) return

            // 一个账号下多任务共享同一次 album/full 预检结果
            val snapshot = xiaoMiApi.fetchAlbumSyncSnapshot(accountId).associateBy { it.albumId }
            for (crontab in crontabs) {
                evaluateAndTriggerCrontab(crontab, snapshot, snapshotOnly)
            }
        } catch (e: Exception) {
            log.warn("账号 {} 处理 MiPush 相册变更推送失败: {}", accountId, e.message)
        }
    }

    private fun evaluateAndTriggerCrontab(
        crontab: Crontab,
        snapshot: Map<Long, AlbumSyncInfo>,
        snapshotOnly: Boolean,
    ) {
        val galleryAlbums = crontab.albums.filterNot { it.isAudioAlbum() }
        if (galleryAlbums.isEmpty()) {
            log.debug("任务[{}:{}]未选择相册资产（仅录音或空列表），跳过云端事件触发", crontab.id, crontab.name)
            return
        }

        val baseline = getLatestSyncCursors(crontab.id)
        if (baseline == null) {
            if (snapshotOnly) {
                // 首次连接收到的历史水位快照不为尚未建立基线的新任务触发全量同步
                log.info("任务[{}:{}]尚未建立位点基线，跳过初始连接快照触发", crontab.id, crontab.name)
                return
            }
            log.info("云端事件触发任务[{}:{}]（首次建立位点基线）", crontab.id, crontab.name)
            taskScheduler.triggerOrScheduleRerun(crontab)
            return
        }

        val changedAlbums = galleryAlbums.mapNotNull { album ->
            val remote = album.remoteKey.toLongOrNull()?.let { snapshot[it] } ?: return@mapNotNull null
            val localTag = baseline[album.remoteKey]
            if (remote.hasChangesSince(localTag)) {
                "${album.name}(${album.remoteKey}): ${localTag ?: "-"} -> ${remote.incrementalTag}"
            } else {
                null
            }
        }

        if (changedAlbums.isEmpty()) {
            log.info("云端事件预检：任务[{}:{}]所选相册水位均无变化，跳过本次触发", crontab.id, crontab.name)
            if (log.isDebugEnabled) {
                val detail = galleryAlbums.joinToString(", ") { album ->
                    val remoteTag = album.remoteKey.toLongOrNull()?.let { snapshot[it]?.incrementalTag }
                    "${album.name}(${album.remoteKey}): local=${baseline[album.remoteKey] ?: "-"}, remote=${remoteTag ?: "-"}"
                }
                log.debug("云端事件预检跳过明细：任务[{}:{}] [{}]", crontab.id, crontab.name, detail)
            }
            return
        }

        log.info(
            "云端事件预检命中：触发任务[{}:{}]增量同步，变更相册=[{}]",
            crontab.id,
            crontab.name,
            changedAlbums.joinToString(", "),
        )
        taskScheduler.triggerOrScheduleRerun(crontab)
    }

    private fun getLatestSyncCursors(crontabId: Long): Map<String, String>? {
        return sql.createQuery(CrontabHistory::class) {
            orderBy(table.startTime.desc())
            where(table.crontabId eq crontabId)
            where(table.syncCursors ne null)
            select(table.syncCursors)
        }.limit(1).execute().firstOrNull()
    }

    private fun findSubscribedXiaomiAccountIds(): Set<Long> {
        return sql.executeQuery(Crontab::class) {
            where(table.enabled eq true)
            where(table.syncMode eq CrontabSyncMode.CURSOR)
            select(table.fetchBy {
                config()
                account {
                    provider()
                }
            })
        }.filter { it.account.provider == CloudProvider.XIAOMI && it.config.subscribeCloudEvents }
            .mapTo(mutableSetOf()) { it.account.id }
    }

    private fun stopClient(accountId: Long) {
        debounceTasks.remove(accountId)?.cancel(false)
        pendingLiveEvent.remove(accountId)
        lastWatermarks.remove(accountId)
        clients.remove(accountId)?.stop()
    }

    private fun stopAllClients() {
        clients.keys.toList().forEach(::stopClient)
    }

    companion object {
        private const val FOLLOW_UP_DELAY_MS = 2_000L
    }
}
