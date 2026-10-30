package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.service.AssetService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.*
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.LocalDate

@Managed
class XiaomiAssetSyncService(private val sql: KSqlClient, private val api: XiaomiCloudApi, private val assets: AssetService) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun refreshByTimeline(crontab: Crontab, history: CrontabHistory, baseline: Map<Long, AlbumTimeline>) {
        val reason = checkTimelineDiffUsable(crontab, baseline)
        if (reason != null) {
            log.warn("时间线对比模式不可用，原因：{}，将使用完整刷新模式", reason)
            refreshFull(crontab, history, captureTimelineSnapshot = true)
        } else {
            log.info("时间线对比模式可用，仅对有变更的日期进行刷新")
            refreshByDiffTimeline(crontab, history, baseline)
        }
    }

    fun refreshFull(
        crontab: Crontab,
        crontabHistory: CrontabHistory,
        captureTimelineSnapshot: Boolean = false,
    ) {
        val albums = crontabAlbums(crontab)

        runBlocking(Dispatchers.IO) {
            val semaphore = Semaphore(5)
            albums.map { album ->
                async { semaphore.withPermit { refreshAlbumFull(album) } }
            }.awaitAll()
        }
        if (captureTimelineSnapshot) {
            sql.executeUpdate(CrontabHistory::class) {
                set(table.timelineSnapshot, fetchAlbumsTimelineSnapshot(crontab.accountId, albums))
                where(table.id eq crontabHistory.id)
            }
        }
    }

    /**
     * 位点同步模式：
     * - 尚无本地位点的新相册走单相册 `allitems(groupId=albumId, tag=0)` 全量回放；
     * - 已有位点的相册走全库实时增量单流 `allitems(groupId=0, tag=minCursor)` 一次追平；
     * - `album/full` 仅用于尽力刷新相册资产总数，不阻断增量同步。
     */
    fun refreshByCursor(
        crontab: Crontab,
        crontabHistory: CrontabHistory,
        cursorBaseline: Map<String, String>
    ) {
        val accountId = crontab.accountId

        // 录音不在相册位点体系内，维持全量路径
        val (audioAlbums, galleryAlbums) = crontabAlbums(crontab).partition { it.isXiaomiRecordingAlbum() }
        audioAlbums.forEach(::refreshAlbumFull)
        if (galleryAlbums.isEmpty()) return

        // 尽力刷新各相册总张数；album/full 存在服务端缓存延迟，不作为增量同步门禁
        refreshXiaomiAlbumCountsBestEffort(accountId, galleryAlbums)

        // 位点写回经由该 Map 的锁串行化，保证多相册并发回放时落库的总是最新快照且单调不回退
        val cursors = cursorBaseline.toMutableMap()
        val commitCursors: (Map<String, String>) -> Unit = { updates ->
            synchronized(cursors) {
                var changed = false
                for ((key, nextCursor) in updates) {
                    val merged = maxSyncCursor(cursors[key], nextCursor)
                    if (cursors[key] != merged) {
                        cursors[key] = merged
                        changed = true
                    }
                }
                if (changed) {
                    sql.executeUpdate(CrontabHistory::class) {
                        set(table.syncCursors, cursors.toMap())
                        where(table.id eq crontabHistory.id)
                    }
                }
            }
        }

        val (incrementalAlbums, initialAlbums) = galleryAlbums.partition { cursorBaseline[it.remoteKey] != null }

        // 1. 尚无基线的新相册：按相册独立从 tag=0 回放，避免触发全账号历史回放
        if (initialAlbums.isNotEmpty()) {
            forEachConcurrently(initialAlbums) { album ->
                refreshAlbumBySyncTag(album, initialTag = "0") { syncTag ->
                    commitCursors(mapOf(album.remoteKey to syncTag))
                }
            }
        }

        if (incrementalAlbums.isEmpty()) return

        // 2. 已有基线的相册：优先使用 groupId=0 全库实时单流一次追平全部已选相册
        val numericStartTag = incrementalAlbums
            .map { cursorBaseline[it.remoteKey]!!.toLongOrNull() }
            .takeIf { list -> list.all { it != null } }
            ?.minOf { it!! }
            ?.toString()

        if (numericStartTag != null) {
            refreshAlbumsByGlobalStream(accountId, incrementalAlbums, numericStartTag, commitCursors)
        } else {
            forEachConcurrently(incrementalAlbums) { album ->
                refreshAlbumBySyncTag(album, initialTag = cursorBaseline[album.remoteKey]!!) { syncTag ->
                    commitCursors(mapOf(album.remoteKey to syncTag))
                }
            }
        }
    }

    private fun refreshByDiffTimeline(
        crontab: Crontab,
        crontabHistory: CrontabHistory,
        albumTimelinesHistory: Map<Long, AlbumTimeline>
    ) {
        val accountId = crontab.accountId

        // 获取相册列表（需要 remoteKey）
        val albums = crontabAlbums(crontab)

        // 1. 获取这些相册最新的 timeline
        val albumTimelinesLatest = fetchAlbumsTimelineSnapshot(accountId, albums)
        val storageTimelineStartAt = Instant.now()
        sql.executeUpdate(CrontabHistory::class) {
            set(table.timelineSnapshot, albumTimelinesLatest)
            where(table.id eq crontabHistory.id)
        }
        log.info(
            "持久化 CrontabHistory ${crontabHistory.id} 的 timelineSnapshot，耗时 {} ms",
            Instant.now().toEpochMilli() - storageTimelineStartAt.toEpochMilli()
        )

        // 2. 对比 timeline，找出有变更的日期
        // remoteID -> AlbumTimeline
        val compareDiffStartAt = Instant.now()
        val albumsDayCountNeedRefresh = mutableMapOf<Long, Set<LocalDate>>()
        for ((albumRemoteId, timelineLatest) in albumTimelinesLatest) {
            val timelineHistory = albumTimelinesHistory[albumRemoteId] ?: EMPTY_ALBUM_TIMELINE
            albumsDayCountNeedRefresh[albumRemoteId] = (timelineLatest - timelineHistory).filter { it.value > 0 }.keys
            sql.executeUpdate(Album::class) {
                set(table.assetCount, timelineLatest.dayCount.values.sum())
                where(table.remoteKey eq albumRemoteId.toString())
                where(table.accountId eq accountId)
            }
        }
        log.info(
            "对比 CrontabHistory ${crontabHistory.id} 的 timelineSnapshot，耗时 {} ms",
            Instant.now().toEpochMilli() - compareDiffStartAt.toEpochMilli()
        )

        // 3. 只刷新这些日期的 Asset（并发执行）
        runBlocking(Dispatchers.IO) {
            val semaphore = Semaphore(10)
            albumsDayCountNeedRefresh.flatMap { (albumRemoteId, dayList) ->
                val album = sql.executeQuery(Album::class) {
                    where(table.remoteKey eq albumRemoteId.toString())
                    where(table.accountId eq accountId)
                    select(table)
                }.firstOrNull() ?: throw IllegalStateException("Cannot find album $albumRemoteId")

                dayList.map { day ->
                    async {
                        semaphore.withPermit {
                            log.info("开始刷新相册 {} 的 {} 日的 Asset", albumRemoteId, day)
                            api.fetchAssetsByAlbumId(album, day) { pageAssets ->
                                assets.saveAssets(pageAssets)
                            }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    /**
     * 从 cursor 起按位点拉取单个相册，每页 UPSERT 后通过 commitCursor 提交续拉位点
     */
    private fun refreshXiaomiAlbumCountsBestEffort(accountId: Long, galleryAlbums: List<Album>) {
        val remoteInfos = try {
            api.fetchAlbumSyncSnapshot(accountId).associateBy { it.albumId }
        } catch (e: Exception) {
            log.debug("刷新账号 {} 相册计数快照失败，继续执行位点同步: {}", accountId, e.message)
            return
        }
        for (album in galleryAlbums) {
            val remote = album.remoteKey.toLongOrNull()?.let { remoteInfos[it] } ?: continue
            if (album.assetCount != remote.totalImageCount) {
                sql.executeUpdate(Album::class) {
                    set(table.assetCount, remote.totalImageCount)
                    where(table.id eq album.id)
                }
            }
        }
    }

    /**
     * 使用 /gallery/allitems?groupId=0 全库单流按位点增量同步多个已有基线的相册。
     * 若起始位点被服务端拒绝，自动回退为各相册独立全量回放。
     */
    private fun refreshAlbumsByGlobalStream(
        accountId: Long,
        albums: List<Album>,
        startTag: String,
        commitCursors: (Map<String, String>) -> Unit,
    ) {
        val albumsByRemoteKey = albums.associateBy { it.remoteKey }
        val firstPage = try {
            api.fetchGlobalAllItemsPage(accountId, albumsByRemoteKey, startTag)
        } catch (e: Exception) {
            if (startTag == "0") throw e
            log.warn("全库位点 {} 拉取失败（{}），回退各相册独立全量重放", startTag, e.message)
            forEachConcurrently(albums) { album ->
                refreshAlbumBySyncTag(album, initialTag = "0") { nextTag ->
                    commitCursors(mapOf(album.remoteKey to nextTag))
                }
            }
            return
        }

        val (syncTag, matchedAssets) = walkSyncTagPages(
            initialTag = startTag,
            initialPage = firstPage,
            fetchNext = { api.fetchGlobalAllItemsPage(accountId, albumsByRemoteKey, it) },
            pageTag = { it.syncTag },
            isLastPage = { it.lastPage },
            pageAssets = { it.assets },
            commitTag = { tag -> commitCursors(albums.associate { it.remoteKey to tag }) },
            stallLogTarget = "全库位点流",
        )

        if (matchedAssets > 0 || syncTag != startTag) {
            log.info(
                "全库位点增量同步完成，相册数={}，命中资产={}，位点 {} -> {}",
                albums.size,
                matchedAssets,
                startTag,
                syncTag,
            )
        }
    }

    /**
     * 从 initialTag 起按位点拉取单个相册，每页 UPSERT 后通过 commitCursor 提交续拉位点
     */
    private fun refreshAlbumBySyncTag(
        album: Album,
        initialTag: String,
        commitCursor: (String) -> Unit
    ) {
        val accountId = album.accountId
        var startTag = initialTag
        // 存量位点被服务端拒绝（失效/参数错误）：首页失败回退 tag=0 全量重放，不中断运行
        val firstPage = try {
            api.fetchAllItemsPage(accountId, album, startTag)
        } catch (e: Exception) {
            if (startTag == "0") throw e
            log.warn("相册 {} 位点 {} 拉取失败（{}），回退全量重放", album.name, startTag, e.message)
            startTag = "0"
            api.fetchAllItemsPage(accountId, album, startTag)
        }
        val (syncTag, _) = walkSyncTagPages(
            initialTag = startTag,
            initialPage = firstPage,
            fetchNext = { api.fetchAllItemsPage(accountId, album, it) },
            pageTag = { it.syncTag },
            isLastPage = { it.lastPage },
            pageAssets = { it.assets },
            commitTag = commitCursor,
            stallLogTarget = "相册 ${album.name}",
        )
        log.info("相册 {} (remoteKey={}) 位点同步完成，当前位点 {}", album.name, album.remoteKey, syncTag)
    }

    private fun <T> forEachConcurrently(items: Iterable<T>, concurrency: Int = 5, action: (T) -> Unit) {
        runBlocking(Dispatchers.IO) {
            val semaphore = Semaphore(concurrency)
            items.map { item ->
                async { semaphore.withPermit { action(item) } }
            }.awaitAll()
        }
    }

    private inline fun <P> walkSyncTagPages(
        initialTag: String,
        initialPage: P,
        fetchNext: (String) -> P,
        pageTag: (P) -> String,
        isLastPage: (P) -> Boolean,
        pageAssets: (P) -> List<Asset>,
        commitTag: (String) -> Unit,
        stallLogTarget: String,
    ): Pair<String, Int> {
        var syncTag = initialTag
        var page = initialPage
        var savedCount = 0
        while (true) {
            val assets = pageAssets(page)
            if (assets.isNotEmpty()) {
                this.assets.saveAssets(assets)
                savedCount += assets.size
            }
            val nextTag = pageTag(page)
            val stalled = nextTag == syncTag
            syncTag = nextTag
            // 每页提交续拉位点，崩溃后从已处理的最后一页继续
            commitTag(syncTag)

            if (isLastPage(page)) break
            // 防御：syncTag 不推进时退出，避免服务端异常导致死循环
            if (stalled) {
                log.warn("{} 的 syncTag 未推进（{}），终止本轮拉取", stallLogTarget, syncTag)
                break
            }
            page = fetchNext(syncTag)
        }
        return syncTag to savedCount
    }

    private fun maxSyncCursor(existing: String?, candidate: String): String {
        if (existing == null) return candidate
        val existingNum = existing.toLongOrNull()
        val candidateNum = candidate.toLongOrNull()
        return if (existingNum != null && candidateNum != null) {
            if (candidateNum >= existingNum) candidate else existing
        } else {
            candidate
        }
    }

    private fun crontabAlbums(crontab: Crontab): List<Album> = sql.executeQuery(Album::class) {
        where(table.id valueIn crontab.albumIds)
        select(table)
    }

    private fun refreshAlbumFull(album: Album) {
        log.info("开始刷新相册 {} 的 Asset", album.id)
        val count = api.fetchAssetsByAlbumId(album) { assets.saveAssets(it) }
        sql.executeUpdate(Album::class) {
            set(table.assetCount, count)
            where(table.id eq album.id)
        }
    }

    private fun fetchAlbumsTimelineSnapshot(accountId: Long, albums: List<Album>): Map<Long, AlbumTimeline> {
        val albumTimelines = mutableMapOf<Long, AlbumTimeline>()
        albums.filterNot { it.isXiaomiRecordingAlbum() }.forEach { album ->
            // remoteID -> AlbumTimeline
            albumTimelines[album.remoteKey.toLong()] = api.fetchAlbumTimeline(accountId, album.remoteKey.toLong())
        }
        return albumTimelines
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
