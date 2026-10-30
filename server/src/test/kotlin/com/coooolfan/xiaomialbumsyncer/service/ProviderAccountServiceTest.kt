package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.config.ICloudApiProperties
import com.coooolfan.xiaomialbumsyncer.controller.ProviderAccountController
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.XiaomiAccountService
import com.coooolfan.xiaomialbumsyncer.controller.ProviderAccountController.Companion.DEFAULT_PROVIDER_ACCOUNT
import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.icloud.ICloudAccountService
import com.coooolfan.xiaomialbumsyncer.model.CloudProvider
import com.coooolfan.xiaomialbumsyncer.model.ProviderAccount
import com.coooolfan.xiaomialbumsyncer.model.dto.XIAOMI_STATE_READY
import com.coooolfan.xiaomialbumsyncer.model.dto.XIAOMI_STATE_UNVERIFIED
import com.coooolfan.xiaomialbumsyncer.model.dto.XiaomiAccountInput
import com.coooolfan.xiaomialbumsyncer.model.dto.readXiaomiAuthState
import com.coooolfan.xiaomialbumsyncer.model.dto.readXiaomiDeviceId
import com.coooolfan.xiaomialbumsyncer.model.dto.readXiaomiPassToken
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.XiaomiTokenManager
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.babyfish.jimmer.UnloadedException
import org.babyfish.jimmer.kt.isLoaded
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.dialect.SQLiteDialect
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.newKSqlClient
import org.babyfish.jimmer.sql.runtime.ConnectionManager
import org.babyfish.jimmer.sql.runtime.DefaultDatabaseNamingStrategy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ProviderAccountServiceTest {

    @Test
    fun xiaomiAccountInputAlwaysLoadsCredentials() {
        val input = XiaomiAccountInput(nickname = "demo", passToken = "pass-token-1", userId = "10001")

        val createdEntity = input.toEntity()
        assertTrue(isLoaded(createdEntity, ProviderAccount::credentials))
        assertEquals("pass-token-1", readXiaomiPassToken(createdEntity.credentials))
        assertTrue(readXiaomiDeviceId(createdEntity.credentials)?.startsWith("wb_") == true)

        val updatedEntity = input.toEntity(id = 42L)
        assertTrue(isLoaded(updatedEntity, ProviderAccount::credentials))
        assertEquals("pass-token-1", readXiaomiPassToken(updatedEntity.credentials))
        assertNull(readXiaomiDeviceId(updatedEntity.credentials))
    }

    @Test
    fun controllerUpdateAndUpsertPassLoadedCredentialsAndPreserveDeviceId(@TempDir directory: Path) {
        withTestService(directory) { sql, service, reconciled ->
            val controller = ProviderAccountController(ProviderAccountService(sql, service, ICloudAccountService(sql, NotifyService(sql), ICloudApiProperties())), service)

            val created = controller.createXiaomi(
                XiaomiAccountInput(nickname = "initial", passToken = "pass-1", userId = "10001")
            )
            assertEquals(XIAOMI_STATE_UNVERIFIED, created.authState)
            val originalDeviceId = readXiaomiDeviceId(sql.findById(ProviderAccount::class, created.id)!!.credentials)
            assertNotNull(originalDeviceId)
            assertTrue(originalDeviceId!!.startsWith("wb_"))

            // 仅修改昵称时 passToken 留空，保留原有凭据和认证状态，也不重连 MiPush
            val renamedOnly = controller.updateXiaomi(
                created.id,
                XiaomiAccountInput(nickname = "nickname-only", passToken = "", userId = "10001")
            )
            assertEquals("nickname-only", renamedOnly.nickname)
            assertEquals(XIAOMI_STATE_UNVERIFIED, renamedOnly.authState)
            val afterRenameOnly = sql.findById(ProviderAccount::class, created.id)!!
            assertEquals("pass-1", readXiaomiPassToken(afterRenameOnly.credentials))
            assertEquals(originalDeviceId, readXiaomiDeviceId(afterRenameOnly.credentials))
            assertTrue(reconciled.isEmpty())

            controller.updateXiaomi(
                created.id,
                XiaomiAccountInput(nickname = "renamed", passToken = "pass-2", userId = "10001")
            )
            val afterUpdate = sql.findById(ProviderAccount::class, created.id)!!
            assertEquals("renamed", afterUpdate.nickname)
            assertEquals("pass-2", readXiaomiPassToken(afterUpdate.credentials))
            assertEquals(originalDeviceId, readXiaomiDeviceId(afterUpdate.credentials))
            assertEquals(listOf<Long?>(created.id), reconciled)

            val legacyAccount = sql.saveCommand(ProviderAccount {
                provider = CloudProvider.XIAOMI
                nickname = "legacy"
                userId = "10002"
                credentials = """{"passToken":"legacy-pass"}"""
            }, SaveMode.INSERT_ONLY).execute().modifiedEntity
            controller.updateXiaomi(
                legacyAccount.id,
                XiaomiAccountInput(nickname = "legacy-updated", passToken = "legacy-pass-2", userId = "10002")
            )
            val afterLegacyUpdate = sql.findById(ProviderAccount::class, legacyAccount.id)!!
            assertEquals("legacy-pass-2", readXiaomiPassToken(afterLegacyUpdate.credentials))
            assertTrue(readXiaomiDeviceId(afterLegacyUpdate.credentials)?.startsWith("wb_") == true)

            val upserted = service.upsertCredentials(userId = "10003", passToken = "qr-pass-1")
            assertEquals(XIAOMI_STATE_READY, upserted.authState)
            val generatedDeviceId = readXiaomiDeviceId(sql.findById(ProviderAccount::class, upserted.id)!!.credentials)
            assertNotNull(generatedDeviceId)

            // 扫码已认证后仅改昵称，保持 READY 状态
            val renamedReady = controller.updateXiaomi(
                upserted.id,
                XiaomiAccountInput(nickname = "my-xiaomi", passToken = null, userId = "10003")
            )
            assertEquals("my-xiaomi", renamedReady.nickname)
            assertEquals(XIAOMI_STATE_READY, renamedReady.authState)
            assertEquals(XIAOMI_STATE_READY, readXiaomiAuthState(sql.findById(ProviderAccount::class, upserted.id)!!.credentials))

            assertThrows(BadRequestException::class.java) {
                controller.createXiaomi(XiaomiAccountInput(nickname = "no-token", passToken = "", userId = "10004"))
            }

            service.upsertCredentials(userId = "10003", passToken = "qr-pass-2")
            val afterUpsertKeep = sql.findById(ProviderAccount::class, upserted.id)!!
            assertEquals("qr-pass-2", readXiaomiPassToken(afterUpsertKeep.credentials))
            assertEquals(generatedDeviceId, readXiaomiDeviceId(afterUpsertKeep.credentials))

            service.upsertCredentials(userId = "10003", passToken = "qr-pass-3", deviceId = "wb_from_qr_login")
            val afterUpsertReplace = sql.findById(ProviderAccount::class, upserted.id)!!
            assertEquals("qr-pass-3", readXiaomiPassToken(afterUpsertReplace.credentials))
            assertEquals("wb_from_qr_login", readXiaomiDeviceId(afterUpsertReplace.credentials))
        }
    }

    @Test
    fun updateFailsFastWhenCredentialsIsUnloaded(@TempDir directory: Path) {
        withTestService(directory) { sql, service, reconciled ->
            val created = service.create(
                XiaomiAccountInput(nickname = "initial", passToken = "pass-1", userId = "20001")
            )
            val partial = ProviderAccount {
                id = created.id
                nickname = "partial-only"
            }
            assertFalse(isLoaded(partial, ProviderAccount::credentials))

            assertThrows(UnloadedException::class.java) {
                service.update(partial, DEFAULT_PROVIDER_ACCOUNT)
            }

            val persisted = sql.findById(ProviderAccount::class, created.id)!!
            assertEquals("initial", persisted.nickname)
            assertEquals("pass-1", readXiaomiPassToken(persisted.credentials))
            assertTrue(reconciled.isEmpty())
        }
    }

    private fun withTestService(
        directory: Path,
        block: (sql: KSqlClient, service: XiaomiAccountService, reconciled: MutableList<Long?>) -> Unit,
    ) {
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = "jdbc:sqlite:${directory.resolve("accounts.db")}"
            maximumPoolSize = 1
            connectionInitSql = "PRAGMA foreign_keys=ON"
        }).use { source ->
            Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate()
            val sql = newKSqlClient {
                setDialect(SQLiteDialect())
                setConnectionManager(ConnectionManager.simpleConnectionManager(source))
                setDatabaseNamingStrategy(DefaultDatabaseNamingStrategy.LOWER_CASE)
            }
            val notify = NotifyService(sql)
            val reconciled = mutableListOf<Long?>()
            val service = XiaomiAccountService(
                sql = sql,
                tokens = XiaomiTokenManager(sql, notify),
            ).apply {
                reconcilePush = { accountId -> reconciled += accountId }
            }
            block(sql, service, reconciled)
        }
    }
}
