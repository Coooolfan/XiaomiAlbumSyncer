package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.controller.CrontabController.Companion.CRONTAB_WITH_ALBUMS_FETCHER
import com.coooolfan.xiaomialbumsyncer.model.CloudProvider
import com.coooolfan.xiaomialbumsyncer.model.CrontabConfig
import com.coooolfan.xiaomialbumsyncer.model.CrontabSyncMode
import com.coooolfan.xiaomialbumsyncer.model.ProviderAccount
import com.coooolfan.xiaomialbumsyncer.model.dto.CrontabCreateInput
import com.coooolfan.xiaomialbumsyncer.model.dto.CrontabUpdateInput
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.dialect.SQLiteDialect
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.newKSqlClient
import org.babyfish.jimmer.sql.runtime.ConnectionManager
import org.babyfish.jimmer.sql.runtime.DefaultDatabaseNamingStrategy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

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
