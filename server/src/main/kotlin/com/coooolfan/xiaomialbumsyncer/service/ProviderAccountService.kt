package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.controller.ProviderAccountController.Companion.DEFAULT_PROVIDER_ACCOUNT
import com.coooolfan.xiaomialbumsyncer.icloud.ICloudAccountService
import com.coooolfan.xiaomialbumsyncer.model.ProviderAccount
import com.coooolfan.xiaomialbumsyncer.model.userId
import com.coooolfan.xiaomialbumsyncer.model.provider
import com.coooolfan.xiaomialbumsyncer.model.CloudProvider
import com.coooolfan.xiaomialbumsyncer.model.dto.XiaomiAccountInput
import com.coooolfan.xiaomialbumsyncer.model.dto.generateXiaomiDeviceId
import com.coooolfan.xiaomialbumsyncer.model.dto.readXiaomiDeviceId
import com.coooolfan.xiaomialbumsyncer.model.dto.readXiaomiPassToken
import com.coooolfan.xiaomialbumsyncer.model.dto.writeXiaomiCredentials
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.MiPushManager
import com.coooolfan.xiaomialbumsyncer.xiaomicloud.TokenManager
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.babyfish.jimmer.sql.fetcher.Fetcher
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed

@Managed
class ProviderAccountService(
    private val sql: KSqlClient,
    private val tokenManager: TokenManager,
    private val icloud: ICloudAccountService,
) {
    @Inject
    private lateinit var miPushManager: MiPushManager

    internal var reconcilePush: (Long?) -> Unit = { accountId ->
        miPushManager.reconcile(forceReconnectAccountId = accountId)
    }
    fun listAll(fetcher: Fetcher<ProviderAccount>): List<ProviderAccount> {
        return sql.executeQuery(ProviderAccount::class) {
            select(table.fetch(fetcher))
        }
    }

    /**
     * 创建小米账号
     */
    fun create(create: XiaomiAccountInput): ProviderAccount {
        return sql.saveCommand(create.toEntity(), SaveMode.INSERT_ONLY).execute(DEFAULT_PROVIDER_ACCOUNT).modifiedEntity
    }

    /**
     * 按小米 userId 写入凭据；已有账号更新 passToken 并失效缓存，新账号使用 userId 作为昵称。
     * 若传入扫码会话使用的 deviceId，一并持久化，保证登录与后续请求使用同一设备标识。
     */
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
                    credentials = writeXiaomiCredentials(passToken, resolvedDeviceId)
                },
                DEFAULT_PROVIDER_ACCOUNT,
            )
        }

        val resolvedDeviceId = deviceId ?: generateXiaomiDeviceId()
        return sql.saveCommand(
            XiaomiAccountInput(nickname = userId, passToken = passToken, userId = userId)
                .toEntity(deviceId = resolvedDeviceId),
            SaveMode.INSERT_ONLY,
        ).execute(DEFAULT_PROVIDER_ACCOUNT).modifiedEntity
    }

    /**
     * 更新小米账号信息及凭据；若新凭据未指定 deviceId，则保留原账号已持久化的 deviceId（缺失时补生成）。
     */
    fun update(account: ProviderAccount, fetcher: Fetcher<ProviderAccount>): ProviderAccount {
        val existing = sql.findById(ProviderAccount::class, account.id)
            ?: throw IllegalArgumentException("账号不存在，ID: ${account.id}")
        require(existing.provider == CloudProvider.XIAOMI) { "请使用 iCloud 登录接口更新该账号" }
        val incomingDeviceId = readXiaomiDeviceId(account.credentials)
        val normalized = if (incomingDeviceId == null) {
            val keptDeviceId = readXiaomiDeviceId(existing.credentials) ?: generateXiaomiDeviceId()
            val passToken = readXiaomiPassToken(account.credentials)
            ProviderAccount(account) {
                credentials = writeXiaomiCredentials(passToken, keptDeviceId)
            }
        } else {
            account
        }
        val result = sql.saveCommand(normalized, SaveMode.UPDATE_ONLY).execute(fetcher)
        tokenManager.invalidateToken(account.id)
        reconcilePush(account.id)
        return result.modifiedEntity
    }

    /**
     * 删除云服务账号；数据库外键级联删除关联相册和定时任务
     */
    fun delete(id: Long) {
        tokenManager.invalidateToken(id)

        icloud.forget(id)
        val rows = sql.deleteById(ProviderAccount::class, id).affectedRowCount(ProviderAccount::class)
        if (rows == 0) {
            throw IllegalArgumentException("账号不存在: $id")
        }
        reconcilePush(null)
    }

}
