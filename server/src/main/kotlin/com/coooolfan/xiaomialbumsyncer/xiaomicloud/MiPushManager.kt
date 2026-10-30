package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import com.coooolfan.xiaomialbumsyncer.config.TaskScheduler
import com.coooolfan.xiaomialbumsyncer.config.XiaomiApiProperties
import com.coooolfan.xiaomialbumsyncer.controller.CrontabController.Companion.CRONTAB_WITH_ALBUMS_FETCHER
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.isXiaomiRecordingAlbum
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
 * 再对启用了云端事件触发的位点增量任务使用全库增量流（groupId=0）做实时预检并触发同步。
 */
@Managed
class MiPushManager(
    private val sql: KSqlClient,
    private val tokenManager: XiaomiTokenManager,
    private val xiaoMiApi: XiaomiCloudApi,
    private val apiProperties: XiaomiApiProperties,
    private val taskScheduler: TaskScheduler,
) {
    private val log = LoggerFactory.getLogger(MiPushManager::class.java)

    private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { r ->
        Thread(r, "mipush-scheduler").apply { isDaemon = true }
    }

    private data class CheckedWatermark(
        val baselineMinCursor: Long,
        val checkedSyncTag: Long,
    )

    private data class PendingPrecheck(
        val crontab: Crontab,
        val albumsWithCursor: List<Pair<Album, Long>>,
        val baselineMinCursor: Long,
        val effectiveCursor: Long,
    )

    private val clients = ConcurrentHashMap<Long, MiPushClient>()
    private val lastWatermarks = ConcurrentHashMap<Long, Long>()
    private val debounceTasks = ConcurrentHashMap<Long, ScheduledFuture<*>>()
    private val pendingLiveEvent = ConcurrentHashMap<Long, AtomicBoolean>()
    private val checkedWatermarks = ConcurrentHashMap<Long, ConcurrentHashMap<Long, CheckedWatermark>>()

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
     * 运行中收到推送事件后的补检入口：在任务结束后异步重新做一次全库位点流预检并按需补跑。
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

                    evaluateCrontabs(
                        accountId = crontab.accountId,
                        crontabs = listOf(crontab),
                        pushedWatermark = null,
                        snapshotOnly = false,
                    )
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
                handleDebouncedPush(accountId, lastWatermarks[accountId], snapshotOnly = !hasLive)
            },
            debounceDelayMs,
            TimeUnit.MILLISECONDS,
        )
        debounceTasks.put(accountId, nextTask)?.cancel(false)
    }

    private fun handleDebouncedPush(accountId: Long, pushedWatermark: Long?, snapshotOnly: Boolean) {
        try {
            val crontabs = sql.executeQuery(Crontab::class) {
                where(table.enabled eq true)
                where(table.syncMode eq CrontabSyncMode.CURSOR)
                where(table.accountId eq accountId)
                select(table.fetch(CRONTAB_WITH_ALBUMS_FETCHER))
            }.filter { it.config.subscribeCloudEvents }

            if (crontabs.isEmpty()) return
            evaluateCrontabs(accountId, crontabs, pushedWatermark, snapshotOnly)
        } catch (e: Exception) {
            log.warn("账号 {} 处理 MiPush 相册变更推送失败: {}", accountId, e.message)
        }
    }

    private fun evaluateCrontabs(
        accountId: Long,
        crontabs: List<Crontab>,
        pushedWatermark: Long?,
        snapshotOnly: Boolean,
    ) {
        val accountChecked = checkedWatermarks.computeIfAbsent(accountId) { ConcurrentHashMap() }
        val pendingChecks = mutableListOf<PendingPrecheck>()

        for (crontab in crontabs) {
            val galleryAlbums = crontab.albums.filterNot { it.isXiaomiRecordingAlbum() }
            if (galleryAlbums.isEmpty()) {
                log.debug("任务[{}:{}]未选择相册资产（仅录音或空列表），跳过云端事件触发", crontab.id, crontab.name)
                continue
            }

            val baseline = getLatestSyncCursors(crontab.id)
            if (baseline == null) {
                if (snapshotOnly) {
                    // 首次连接收到的历史水位快照不为尚未建立基线的新任务触发全量同步
                    log.info("任务[{}:{}]尚未建立位点基线，跳过初始连接快照触发", crontab.id, crontab.name)
                    continue
                }
                log.info("云端事件触发任务[{}:{}]（首次建立位点基线）", crontab.id, crontab.name)
                accountChecked.remove(crontab.id)
                taskScheduler.triggerOrScheduleRerun(crontab)
                continue
            }

            val missingBaseline = galleryAlbums.any { baseline[it.remoteKey] == null }
            if (missingBaseline && !snapshotOnly) {
                log.info("云端事件触发任务[{}:{}]（存在尚未建立基线的新相册）", crontab.id, crontab.name)
                accountChecked.remove(crontab.id)
                taskScheduler.triggerOrScheduleRerun(crontab)
                continue
            }

            var nonNumericRaw: String? = null
            val albumsWithCursor = mutableListOf<Pair<Album, Long>>()
            for (album in galleryAlbums) {
                val raw = baseline[album.remoteKey] ?: continue
                val parsed = raw.toLongOrNull()
                if (parsed == null) {
                    nonNumericRaw = raw
                    break
                }
                albumsWithCursor.add(album to parsed)
            }
            if (nonNumericRaw != null) {
                // 非数值游标无法与全局水位做数值比较，保守触发同步
                log.info("云端事件触发任务[{}:{}]（存在非数值游标 {}）", crontab.id, crontab.name, nonNumericRaw)
                accountChecked.remove(crontab.id)
                taskScheduler.triggerOrScheduleRerun(crontab)
                continue
            }
            if (albumsWithCursor.isEmpty()) {
                log.info("任务[{}:{}]尚无已建立位点基线的相册，跳过初始连接快照触发", crontab.id, crontab.name)
                continue
            }

            val baselineMin = albumsWithCursor.minOf { it.second }
            val checkedSyncTag = accountChecked[crontab.id]
                ?.takeIf { it.baselineMinCursor == baselineMin }
                ?.checkedSyncTag
            val effectiveCursor = maxOf(baselineMin, checkedSyncTag ?: Long.MIN_VALUE)

            // 本地已追平且严格领先于推送水位时，零 HTTP 请求直接跳过
            if (pushedWatermark != null && effectiveCursor > pushedWatermark) {
                log.info(
                    "云端事件预检：任务[{}:{}]本地水位已领先 ({} > {})，跳过本次触发",
                    crontab.id,
                    crontab.name,
                    effectiveCursor,
                    pushedWatermark,
                )
                continue
            }

            pendingChecks.add(
                PendingPrecheck(
                    crontab = crontab,
                    albumsWithCursor = albumsWithCursor,
                    baselineMinCursor = baselineMin,
                    effectiveCursor = effectiveCursor,
                )
            )
        }

        if (pendingChecks.isEmpty()) return

        // 同一账号下多任务共享一次 /gallery/allitems?groupId=0 实时增量流扫描
        val scanStart = pendingChecks.minOf { it.effectiveCursor }.toString()
        val scanResult = scanGlobalChanges(accountId, scanStart)
        if (scanResult == null) {
            // 扫描失败（例如旧位点失效或超出预检页数上限），保守触发全部待检任务交由流水线兜底
            for (check in pendingChecks) {
                accountChecked.remove(check.crontab.id)
                log.info("云端事件预检降级：直接触发任务[{}:{}]执行位点同步", check.crontab.id, check.crontab.name)
                taskScheduler.triggerOrScheduleRerun(check.crontab)
            }
            return
        }

        for (check in pendingChecks) {
            val changedAlbums = check.albumsWithCursor.mapNotNull { (album, localCursor) ->
                if (!scanResult.latestTagByGroupId.containsKey(album.remoteKey)) return@mapNotNull null
                val seenTag = scanResult.latestTagByGroupId[album.remoteKey]
                if (seenTag == null || seenTag >= localCursor) {
                    "${album.name}(${album.remoteKey}): local=$localCursor -> tag=${seenTag ?: "?"}"
                } else {
                    null
                }
            }

            if (changedAlbums.isEmpty()) {
                scanResult.finalSyncTag?.let { finalTag ->
                    if (finalTag >= check.effectiveCursor) {
                        accountChecked[check.crontab.id] = CheckedWatermark(check.baselineMinCursor, finalTag)
                    }
                }
                log.info(
                    "云端事件预检：任务[{}:{}]所选相册均无变更，跳过本次触发",
                    check.crontab.id,
                    check.crontab.name,
                )
                continue
            }

            accountChecked.remove(check.crontab.id)
            log.info(
                "云端事件预检命中：触发任务[{}:{}]增量同步，变更相册=[{}]",
                check.crontab.id,
                check.crontab.name,
                changedAlbums.joinToString(", "),
            )
            taskScheduler.triggerOrScheduleRerun(check.crontab)
        }
    }

    private data class GlobalScanResult(
        val latestTagByGroupId: Map<String, Long?>,
        val finalSyncTag: Long?,
    )

    private fun scanGlobalChanges(accountId: Long, startTag: String): GlobalScanResult? {
        val seenTags = LinkedHashMap<String, Long?>()
        var currentTag = startTag
        var pages = 0
        try {
            while (pages < MAX_PRECHECK_PAGES) {
                val page = xiaoMiApi.fetchGlobalAllItemsPage(accountId, emptyMap(), currentTag)
                pages++
                for ((groupId, tag) in page.latestTagByGroupId) {
                    if (!seenTags.containsKey(groupId)) {
                        seenTags[groupId] = tag
                    } else {
                        val prev = seenTags[groupId]
                        seenTags[groupId] = if (prev != null && tag != null) maxOf(prev, tag) else null
                    }
                }
                val stalled = page.syncTag == currentTag
                currentTag = page.syncTag
                if (page.lastPage) {
                    return GlobalScanResult(seenTags, currentTag.toLongOrNull())
                }
                if (stalled) {
                    log.warn("账号 {} 云端事件预检的 syncTag 未推进（{}），终止扫描", accountId, currentTag)
                    return GlobalScanResult(seenTags, currentTag.toLongOrNull())
                }
            }
            log.info("账号 {} 云端事件预检翻页达到上限（{} 页），直接交由任务流水线同步", accountId, MAX_PRECHECK_PAGES)
            return null
        } catch (e: Exception) {
            log.warn("账号 {} 云端事件全库流预检失败（tag={}）: {}", accountId, currentTag, e.message)
            return null
        }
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
        checkedWatermarks.remove(accountId)
        clients.remove(accountId)?.stop()
    }

    private fun stopAllClients() {
        clients.keys.toList().forEach(::stopClient)
    }

    companion object {
        private const val FOLLOW_UP_DELAY_MS = 2_000L
        private const val MAX_PRECHECK_PAGES = 50
    }
}
