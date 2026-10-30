package com.coooolfan.xiaomialbumsyncer.xiaomicloud

import com.coooolfan.xiaomialbumsyncer.controller.ProviderAccountController.Companion.DEFAULT_PROVIDER_ACCOUNT
import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.model.dto.*
import org.noear.solon.annotation.Inject
import com.coooolfan.xiaomialbumsyncer.utils.kotlinObjectMapper
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.fetcher.Fetcher
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.annotation.Managed
import java.util.concurrent.ConcurrentHashMap

@Managed
class XiaomiAccountService(private val sql: KSqlClient, private val tokens: XiaomiTokenManager) {
    private val locks = Array(64) { Any() }
    private val sessions = ConcurrentHashMap<Long, XiaomiAccountSession>()

    internal fun <T> withAccount(id: Long, action: (ProviderAccount, XiaomiAccountSession) -> T): T =
        synchronized(locks[id.hashCode() and 63]) {
            val account = sql.findById(ProviderAccount::class, id) ?: throw BadRequestException("账号不存在")
            require(account.provider == CloudProvider.XIAOMI) { "该账号不是小米账号" }
            action(account, sessions.computeIfAbsent(id) { XiaomiAccountSession() })
        }

    fun create(input: XiaomiAccountInput, fetcher: Fetcher<ProviderAccount> = DEFAULT_PROVIDER_ACCOUNT): ProviderAccount =
        sql.saveCommand(input.toEntity(), SaveMode.INSERT_ONLY).execute(fetcher).modifiedEntity

    @Inject
    private lateinit var miPushManager: MiPushManager

    internal var reconcilePush: (Long?) -> Unit = { accountId ->
        miPushManager.reconcile(forceReconnectAccountId = accountId)
    }
    fun upsertCredentials(userId: String, passToken: String, deviceId: String? = null): ProviderAccount {
        val existing = sql.executeQuery(ProviderAccount::class) {
            where(table.userId eq userId)
            where(table.provider eq CloudProvider.XIAOMI)
            select(table)
        }.firstOrNull()

        if (existing != null) {
            val resolvedDeviceId = deviceId
                ?: readXiaomiDeviceId(existing.credentials)
                ?: generateXiaomiDeviceId()
            return update(
                ProviderAccount(existing) {
                    credentials = writeXiaomiCredentials(passToken, resolvedDeviceId, XIAOMI_STATE_READY)
                },
                DEFAULT_PROVIDER_ACCOUNT,
            )
        }

        val resolvedDeviceId = deviceId ?: generateXiaomiDeviceId()
        return sql.saveCommand(
            XiaomiAccountInput(nickname = userId, passToken = passToken, userId = userId)
                .toEntity(deviceId = resolvedDeviceId, state = XIAOMI_STATE_READY),
            SaveMode.INSERT_ONLY,
        ).execute(DEFAULT_PROVIDER_ACCOUNT).modifiedEntity
    }

    /**
     * 更新小米账号信息及可选凭据；passToken 留空时保留原有凭据与 deviceId。
     * 仅修改昵称时保留原有认证状态，不清除 token 缓存也不重连 MiPush。
     */
    fun update(id: Long, input: XiaomiAccountInput, fetcher: Fetcher<ProviderAccount>): ProviderAccount {
        val existing = sql.findById(ProviderAccount::class, id)
            ?: throw IllegalArgumentException("账号不存在，ID: $id")
        require(existing.provider == CloudProvider.XIAOMI) { "请使用 iCloud 登录接口更新该账号" }

        val nextUserId = input.userId.trim()
        if (nextUserId.isEmpty()) throw BadRequestException("User ID 不能为空")
        val nextNickname = input.nickname.trim().ifBlank { nextUserId }
        val nextPassToken = input.passToken?.trim().orEmpty()

        if (nextPassToken.isEmpty()) {
            val userIdChanged = nextUserId != existing.userId
            val updated = ProviderAccount {
                this.id = id
                nickname = nextNickname
                userId = nextUserId
                if (userIdChanged) {
                    val existingPassToken = readXiaomiPassToken(existing.credentials)
                    val keptDeviceId = readXiaomiDeviceId(existing.credentials) ?: generateXiaomiDeviceId()
                    credentials = writeXiaomiCredentials(existingPassToken, keptDeviceId, XIAOMI_STATE_UNVERIFIED)
                }
            }
            val result = sql.saveCommand(updated, SaveMode.UPDATE_ONLY).execute(fetcher)
            if (userIdChanged) {
                tokens.invalidateToken(id)
                sessions.remove(id)
                reconcilePush(id)
            }
            return result.modifiedEntity
        }

        return update(
            input.copy(nickname = nextNickname, userId = nextUserId, passToken = nextPassToken).toEntity(id),
            fetcher,
        )
    }

    /**
     * 更新小米账号信息及凭据；若新凭据未指定 deviceId，则保留原账号已持久化的 deviceId（缺失时补生成）。
     */
    fun update(account: ProviderAccount, fetcher: Fetcher<ProviderAccount>): ProviderAccount = withAccount(account.id) { existing, session ->
        val incoming = kotlinObjectMapper.readTree(account.credentials) as ObjectNode
        if (!incoming.hasNonNull("deviceId")) {
            incoming.put("deviceId", readXiaomiDeviceId(existing.credentials) ?: generateXiaomiDeviceId())
        }
        if (existing.userId == account.userId) {
            kotlinObjectMapper.readTree(existing.credentials).get("xiaomiE2ee")?.let {
                incoming.set<JsonNode>("xiaomiE2ee", it)
            }
        }
        val result = sql.saveCommand(ProviderAccount(account) {
            credentials = kotlinObjectMapper.writeValueAsString(incoming)
        }, SaveMode.UPDATE_ONLY).execute(fetcher).modifiedEntity
        tokens.invalidateToken(account.id)
        if (existing.userId != account.userId) {
            session.e2eeVerificationAlerted = false
            session.lastE2eeCaptchaPush = 0
        }
        reconcilePush(account.id)
        result
    }

    fun delete(id: Long) = withAccount(id) { _, _ ->
        sql.deleteById(ProviderAccount::class, id)
        tokens.invalidateToken(id)
        sessions.remove(id)
        reconcilePush(null)
        Unit
    }
}

internal class XiaomiAccountSession {
    var e2eeVerificationAlerted = false
    var lastE2eeCaptchaPush = 0L
}
