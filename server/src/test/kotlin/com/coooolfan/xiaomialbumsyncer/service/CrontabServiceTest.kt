package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.controller.CrontabController.Companion.CRONTAB_WITH_ALBUMS_FETCHER
import com.coooolfan.xiaomialbumsyncer.model.Album
import com.coooolfan.xiaomialbumsyncer.model.Asset
import com.coooolfan.xiaomialbumsyncer.model.AssetType
import com.coooolfan.xiaomialbumsyncer.model.CloudProvider
import com.coooolfan.xiaomialbumsyncer.model.CrontabConfig
import com.coooolfan.xiaomialbumsyncer.model.CrontabHistory
import com.coooolfan.xiaomialbumsyncer.model.CrontabHistoryDetail
import com.coooolfan.xiaomialbumsyncer.model.CrontabSyncMode
import com.coooolfan.xiaomialbumsyncer.model.ProviderAccount
import com.coooolfan.xiaomialbumsyncer.model.dto.CrontabCreateInput
import com.coooolfan.xiaomialbumsyncer.model.dto.CrontabUpdateInput
import com.coooolfan.xiaomialbumsyncer.utils.CrontabHistoryFailedDetailsCountResolver
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.dialect.SQLiteDialect
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.newKSqlClient
import org.babyfish.jimmer.sql.runtime.ConnectionManager
import org.babyfish.jimmer.sql.runtime.DefaultDatabaseNamingStrategy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant

class CrontabServiceTest {

    @Test
    fun partialUpdateValidatesAgainstExistingStateAndRefreshesSelectively(@TempDir directory: Path) {
        withTestService(directory) { sql, service, refreshes ->
            val xiaomiAccountId = insertAccount(sql, CloudProvider.XIAOMI, "10001")
            val icloudAccountId = insertAccount(sql, CloudProvider.ICLOUD, "apple@example.com")

            val cursorTask = service.createCrontab(
                CrontabCreateInput(
                    name = "cursor-task",
                    description = "initial",
                    enabled = true,
                    syncMode = CrontabSyncMode.CURSOR,
                    config = baseConfig(subscribeCloudEvents = false),
                    accountId = xiaomiAccountId,
                    albumIds = emptyList(),
                ),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )
            refreshes.clear()

            // 仅修改描述：不重建调度任务、不重连推送
            val afterDesc = service.updateCrontab(
                cursorTask.id,
                CrontabUpdateInput(description = "updated-desc"),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )
            assertEquals("updated-desc", afterDesc.description)
            assertEquals(listOf(false to false), refreshes)
            refreshes.clear()

            // 仅修改名称：只重建调度任务，不重连推送
            val afterRename = service.updateCrontab(
                cursorTask.id,
                CrontabUpdateInput(name = "cursor-task-renamed"),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )
            assertEquals("cursor-task-renamed", afterRename.name)
            assertEquals(listOf(true to false), refreshes)
            refreshes.clear()

            // 仅修改 config 开启云端事件触发：复用库中 CURSOR 模式校验通过，同时刷新调度与推送
            val afterEnablePush = service.updateCrontab(
                cursorTask.id,
                CrontabUpdateInput(config = baseConfig(subscribeCloudEvents = true)),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )
            assertTrue(afterEnablePush.config.subscribeCloudEvents)
            assertEquals(listOf(true to true), refreshes)
            refreshes.clear()

            // 已开启云端事件触发时，仅把 syncMode 改为 TIMELINE 应结合库中 config 校验失败
            assertThrows(IllegalArgumentException::class.java) {
                service.updateCrontab(
                    cursorTask.id,
                    CrontabUpdateInput(syncMode = CrontabSyncMode.TIMELINE),
                    CRONTAB_WITH_ALBUMS_FETCHER,
                )
            }
            assertTrue(refreshes.isEmpty())

            // 仅切换 enabled：不查校验配置，同时刷新调度与推送
            val afterToggle = service.updateCrontab(
                cursorTask.id,
                CrontabUpdateInput(enabled = false),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )
            assertFalse(afterToggle.enabled)
            assertEquals(listOf(true to true), refreshes)
            refreshes.clear()

            // iCloud CURSOR 任务仅通过 config 开启云端事件触发应被拒绝
            val icloudTask = service.createCrontab(
                CrontabCreateInput(
                    name = "icloud-task",
                    description = "",
                    enabled = true,
                    syncMode = CrontabSyncMode.CURSOR,
                    config = baseConfig(subscribeCloudEvents = false),
                    accountId = icloudAccountId,
                    albumIds = emptyList(),
                ),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )
            refreshes.clear()
            assertThrows(IllegalArgumentException::class.java) {
                service.updateCrontab(
                    icloudTask.id,
                    CrontabUpdateInput(config = baseConfig(subscribeCloudEvents = true)),
                    CRONTAB_WITH_ALBUMS_FETCHER,
                )
            }
            assertTrue(refreshes.isEmpty())
        }
    }

    @Test
    fun historyGroupsAndResolverCountFailedDetails(@TempDir directory: Path) {
        withTestService(directory) { sql, service, _ ->
            val accountId = insertAccount(sql, CloudProvider.XIAOMI, "10009")
            val album = sql.saveCommand(Album {
                this.accountId = accountId
                remoteKey = "1"
                name = "Camera"
                shadow = false
                assetCount = 2
                lastUpdateTime = Instant.EPOCH
            }, SaveMode.INSERT_ONLY).execute().modifiedEntity
            val asset1 = sql.saveCommand(Asset {
                remoteKey = "a1"
                albumId = album.id
                fileName = "1.jpg"
                type = AssetType.IMAGE
                dateTaken = Instant.EPOCH
                checksum = "c1"
                mimeType = "image/jpeg"
                title = "1"
                size = 10
            }, SaveMode.INSERT_ONLY).execute().modifiedEntity
            val asset2 = sql.saveCommand(Asset {
                remoteKey = "a2"
                albumId = album.id
                fileName = "2.jpg"
                type = AssetType.IMAGE
                dateTaken = Instant.EPOCH
                checksum = "c2"
                mimeType = "image/jpeg"
                title = "2"
                size = 10
            }, SaveMode.INSERT_ONLY).execute().modifiedEntity

            val crontab = service.createCrontab(
                CrontabCreateInput(
                    name = "daily",
                    description = "",
                    enabled = true,
                    syncMode = CrontabSyncMode.CURSOR,
                    config = baseConfig(subscribeCloudEvents = false),
                    accountId = accountId,
                    albumIds = listOf(album.id),
                ),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )

            fun insertHistory(startSec: Long, endSec: Long?): Long =
                sql.saveCommand(CrontabHistory {
                    crontabId = crontab.id
                    startTime = Instant.ofEpochSecond(startSec)
                    endTime = endSec?.let { Instant.ofEpochSecond(it) }
                    fetchedAllAssets = endSec != null
                }, SaveMode.INSERT_ONLY).execute().modifiedEntity.id

            fun insertDetail(
                historyId: Long,
                assetId: Long,
                downloadOk: Boolean,
                sha1Ok: Boolean = true,
                exifOk: Boolean = true,
                fsTimeOk: Boolean = true,
            ) {
                sql.saveCommand(CrontabHistoryDetail {
                    crontabHistoryId = historyId
                    this.assetId = assetId
                    downloadTime = Instant.EPOCH
                    filePath = "/tmp/$assetId.jpg"
                    downloadCompleted = downloadOk
                    sha1Verified = sha1Ok
                    exifFilled = exifOk
                    fsTimeUpdated = fsTimeOk
                }, SaveMode.INSERT_ONLY).execute()
            }

            // 1. 两条连续 0 资产已完成记录（折叠为 1 组）
            val zero1 = insertHistory(100, 101)
            val zero2 = insertHistory(200, 201)
            // 2. 全部成功（2/2）
            val okHistory = insertHistory(300, 305)
            insertDetail(okHistory, asset1.id, downloadOk = true)
            insertDetail(okHistory, asset2.id, downloadOk = true)
            // 3. 部分失败（1 成功，1 EXIF 失败）
            val partialHistory = insertHistory(400, 405)
            insertDetail(partialHistory, asset1.id, downloadOk = true)
            insertDetail(partialHistory, asset2.id, downloadOk = true, exifOk = false)
            // 4. 全部失败（2 下载失败）
            val failedHistory = insertHistory(500, 505)
            insertDetail(failedHistory, asset1.id, downloadOk = false)
            insertDetail(failedHistory, asset2.id, downloadOk = false)
            // 5. 异常中断（endTime 为 null）
            val interruptedHistory = insertHistory(600, null)

            val page = service.listCrontabHistoryGroups(crontab.id, pageIndex = 0, pageSize = 10)
            assertEquals(5, page.rows.size)

            val byId = page.rows.associateBy { it.historyId }
            assertEquals(0L, byId[interruptedHistory]!!.detailsCount)
            assertEquals(0L, byId[interruptedHistory]!!.failedDetailsCount)
            assertEquals(2L, byId[failedHistory]!!.detailsCount)
            assertEquals(2L, byId[failedHistory]!!.failedDetailsCount)
            assertEquals(2L, byId[partialHistory]!!.detailsCount)
            assertEquals(1L, byId[partialHistory]!!.failedDetailsCount)
            assertEquals(2L, byId[okHistory]!!.detailsCount)
            assertEquals(0L, byId[okHistory]!!.failedDetailsCount)
            assertEquals(2L, byId[zero2]!!.runCount)
            assertEquals(0L, byId[zero2]!!.failedDetailsCount)

            val resolved = CrontabHistoryFailedDetailsCountResolver(sql)
                .resolve(listOf(zero1, okHistory, partialHistory, failedHistory, interruptedHistory))
            assertEquals(0L, resolved[zero1])
            assertEquals(0L, resolved[okHistory])
            assertEquals(1L, resolved[partialHistory])
            assertEquals(2L, resolved[failedHistory])
            assertEquals(0L, resolved[interruptedHistory])

            // 下载流水线持有完整历史和只加载名称的相册，插入明细不能级联保存这些关联。
            runBlocking {
                val history = service.createCrontabHistory(crontab)
                service.withRunningHistory(history) {
                    service.finishCrontabHistoryFetchedAllAssets(history)
                    val items = listOf(asset2, asset1).mapIndexed { i, source ->
                        CrontabHistoryDetail {
                            crontabHistory = history
                            asset = Asset(source) {
                                this.album = Album { id = album.id; name = "loaded-name" }
                            }
                            downloadTime = Instant.EPOCH
                            filePath = "/tmp/${source.id}.jpg"
                            downloadCompleted = i == 0
                            sha1Verified = true
                            exifFilled = false
                            fsTimeUpdated = true
                        }
                    }
                    assertTrue(service.insertCrontabHistoryDetails(emptyList()).isEmpty())
                    val invalid = CrontabHistoryDetail(items.last()) { asset = Asset { id = Long.MAX_VALUE } }
                    assertThrows(Exception::class.java) {
                        service.insertCrontabHistoryDetails(listOf(items.first(), invalid))
                    }
                    assertEquals(0L, service.getCrontabCurrentStats(crontab.id).assetCount)
                    val saved = service.insertCrontabHistoryDetails(items)
                    assertEquals(2, saved.map { it.id }.toSet().size)
                    saved.zip(items).forEach { (row, item) ->
                        val actual = sql.findOneById(CrontabHistoryDetail::class, row.id)
                        assertEquals(item.filePath, actual.filePath)
                        assertEquals(item.asset.id, row.asset.id)
                        assertEquals("loaded-name", row.asset.album.name)
                        assertEquals(accountId, row.crontabHistory.crontab.accountId)
                    }
                    assertEquals("Camera", sql.findOneById(Album::class, album.id).name)
                    val stats = service.getCrontabCurrentStats(crontab.id)
                    assertEquals(listOf(2L, 1L, 1L, 0L, 0L), listOf(stats.assetCount, stats.downloadCompletedCount,
                        stats.sha1VerifiedCount, stats.exifFilledCount, stats.fsTimeUpdatedCount))
                }
            }
        }
    }

    @Test
    fun statsTrackOnlyTheCurrentHistoryAndResetAfterAbort(@TempDir directory: Path) {
        withTestService(directory) { sql, service, _ ->
            val account = insertAccount(sql, CloudProvider.XIAOMI, "10010")
            val config = baseConfig(false).copy(downloaders = 3, reuseExifTool = true)
            val crontab = service.createCrontab(
                CrontabCreateInput(
                    name = "running", description = "", enabled = true, syncMode = CrontabSyncMode.FULL,
                    config = config, accountId = account, albumIds = emptyList(),
                ),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )
            // 中断记录的时间比本轮更晚，不能依赖时钟排序猜测当前 ID。
            sql.saveCommand(CrontabHistory {
                crontabId = crontab.id
                startTime = Instant.now().plusSeconds(3600)
                endTime = null
                fetchedAllAssets = true
            }, SaveMode.INSERT_ONLY).execute()
            fun stats() = service.getCrontabCurrentStats(crontab.id)
            assertNull(stats().historyId)
            val aborted = assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    val history = service.createCrontabHistory(crontab)
                    service.withRunningHistory(history) { progress ->
                        assertEquals(history.id, stats().historyId)
                        assertNull(stats().assetCount)
                        assertTrue(history.crontab.config.reuseExifTool)
                        service.finishCrontabHistoryFetchedAllAssets(history)
                        progress.transfer {
                            progress.written(4096)
                            val current = stats()
                            assertFalse(current.adaptiveDownloads)
                            assertEquals(3, current.downloadLimit)
                            assertEquals(0L, current.assetCount)
                            assertEquals(4096L, current.downloadedBytes)
                            assertEquals(1, current.activeDownloads)
                            assertTrue(current.bytesPerSecond > 0)
                        }
                        error("simulated abort")
                    }
                }
            }
            assertEquals("simulated abort", aborted.message)
            assertNull(stats().historyId)
            assertEquals(0L, stats().downloadedBytes)
            val updated = service.updateCrontab(
                crontab.id,
                CrontabUpdateInput(config = config.copy(adaptiveDownloads = true, reuseExifTool = false)),
                CRONTAB_WITH_ALBUMS_FETCHER,
            )
            runBlocking {
                val history = service.createCrontabHistory(updated)
                service.withRunningHistory(history) {
                    assertTrue(stats().adaptiveDownloads)
                    assertEquals(16, stats().downloadLimit)
                    assertFalse(history.crontab.config.reuseExifTool)
                    assertEquals(0L, stats().downloadedBytes)
                    service.finishCrontabHistory(history)
                    assertNull(stats().historyId)
                }
            }
        }
    }

    private fun baseConfig(subscribeCloudEvents: Boolean) = CrontabConfig(
        expression = "0 0 * * * ?",
        timeZone = "Asia/Shanghai",
        targetPath = "/tmp/download",
        downloadImages = true,
        downloadVideos = true,
        rewriteExifTime = false,
        rewriteExifTimeZone = null,
        subscribeCloudEvents = subscribeCloudEvents,
    )

    private fun insertAccount(sql: KSqlClient, provider: CloudProvider, userId: String): Long =
        sql.saveCommand(ProviderAccount {
            this.provider = provider
            nickname = userId
            this.userId = userId
            credentials = """{"passToken":"dummy"}"""
        }, SaveMode.INSERT_ONLY).execute().modifiedEntity.id

    private fun withTestService(
        directory: Path,
        block: (sql: KSqlClient, service: CrontabService, refreshes: MutableList<Pair<Boolean, Boolean>>) -> Unit,
    ) {
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = "jdbc:sqlite:${directory.resolve("crontabs.db")}"
            maximumPoolSize = 1
            connectionInitSql = "PRAGMA foreign_keys=ON"
        }).use { source ->
            Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate()
            val sql = newKSqlClient {
                setDialect(SQLiteDialect())
                setConnectionManager(ConnectionManager.simpleConnectionManager(source))
                setDatabaseNamingStrategy(DefaultDatabaseNamingStrategy.LOWER_CASE)
            }
            val refreshes = mutableListOf<Pair<Boolean, Boolean>>()
            val service = CrontabService(sql).apply {
                onRefreshSchedulers = { reloadJobs, reconcilePush ->
                    refreshes += reloadJobs to reconcilePush
                }
            }
            block(sql, service, refreshes)
        }
    }
}
