package com.coooolfan.xiaomialbumsyncer.icloud

import com.coooolfan.xiaomialbumsyncer.config.ICloudApiProperties
import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.utils.kotlinObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.util.concurrent.ConcurrentHashMap
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory

@Managed
class ICloudAccountService(
    private val sql: KSqlClient,
    private val notifications: com.coooolfan.xiaomialbumsyncer.service.NotifyService,
    private val icloudApi: ICloudApiProperties,
) {
    private val mapper = kotlinObjectMapper
    private val log = LoggerFactory.getLogger(javaClass)
    private val alerted = ConcurrentHashMap.newKeySet<Long>()
    private val clients = ConcurrentHashMap<Long, ICloudClient>()

    @Synchronized fun login(input: ICloudLoginInput): ICloudAccountStatus {
        val appleId = input.appleId.trim()
        require(appleId.isNotBlank()) { "Apple 账号不能为空" }
        require(input.domain in setOf("com", "cn")) { "iCloud 区域必须为 com 或 cn" }
        val existing = if (input.accountId != null) sql.findById(ProviderAccount::class, input.accountId)
            ?: throw BadRequestException("账号不存在") else sql.executeQuery(ProviderAccount::class) {
            where(table.provider eq CloudProvider.ICLOUD)
            where(table.userId eq appleId)
            select(table)
        }.firstOrNull()
        require(existing == null || (existing.provider == CloudProvider.ICLOUD && existing.userId == appleId)) { "重新登录不能更换账号" }
        val previous = existing?.let {
            runCatching { mapper.readValue<ICloudCredentials>(it.credentials) }.getOrNull()
        }
        val nextNickname = input.nickname.trim().ifBlank { appleId }

        // 已认证账号仅修改昵称时直接更新数据库，不触发重新登录与双重认证。
        if (existing != null && previous != null && input.password.isBlank() && previous.domain == input.domain && previous.state == "READY") {
            sql.saveCommand(ProviderAccount {
                id = existing.id
                nickname = nextNickname
            }, SaveMode.UPDATE_ONLY).execute()
            return ICloudAccountStatus(existing.id, previous.state, previous.domain)
        }

        val resolvedPassword = input.password.ifBlank { previous?.password.orEmpty() }
        require(resolvedPassword.isNotBlank()) { "Apple 账号和密码不能为空" }
        val credentials = if (previous?.domain == input.domain) previous.copy(password = resolvedPassword)
            else ICloudCredentials(appleId, resolvedPassword, input.domain)
        val client = open(credentials)
        log.info("iCloud 登录开始 accountId={} domain={} clientId={}", existing?.id, input.domain, credentials.clientId)
        val ready = try { client.login() } catch (e: ICloudApiException) { throw BadRequestException(e.message.orEmpty()) }
        val nextState = if (ready) "READY" else "MFA_REQUIRED"
        val account = sql.saveCommand(ProviderAccount {
            if (existing != null) id = existing.id
            provider = CloudProvider.ICLOUD
            userId = appleId
            nickname = nextNickname
            this.credentials = mapper.writeValueAsString(client.credentials.copy(state = nextState))
        }, if (existing == null) SaveMode.INSERT_ONLY else SaveMode.UPDATE_ONLY).execute().modifiedEntity
        clients[account.id] = client
        log.info("iCloud 登录完成 accountId={} clientId={} state={}", account.id, credentials.clientId, if (ready) "READY" else "MFA_REQUIRED")
        if (ready) alerted.remove(account.id)
        return ICloudAccountStatus(account.id, nextState, credentials.domain)
    }

    fun status(accountId: Long): ICloudAccountStatus {
        val account = sql.findById(ProviderAccount::class, accountId) ?: throw BadRequestException("账号不存在")
        require(account.provider == CloudProvider.ICLOUD) { "该账号不是 iCloud 账号" }
        val credentials = mapper.readValue<ICloudCredentials>(account.credentials)
        return ICloudAccountStatus(accountId, credentials.state, credentials.domain)
    }

    fun verify(accountId: Long, code: String): ICloudAccountStatus = withClient(accountId, verifying = true) { client ->
        log.info("iCloud 验证开始 accountId={}", accountId)
        client.verify(code)
        log.info("iCloud 验证完成 accountId={}", accountId)
        ICloudAccountStatus(accountId, "READY", client.credentials.domain)
    }

    internal fun <T> withClient(accountId: Long, verifying: Boolean = false, action: (ICloudClient) -> T): T {
        // 删除的账号即使曾经被缓存，也不能继续发起请求。
        val account = sql.findById(ProviderAccount::class, accountId) ?: throw BadRequestException("账号不存在")
        require(account.provider == CloudProvider.ICLOUD) { "该账号不是 iCloud 账号" }
        val persisted = mapper.readValue<ICloudCredentials>(account.credentials)
        // 等待用户输入双重认证验证码期间，避免后台同步请求重跑登录而覆盖 2FA 会话或改写状态。
        if (!verifying && persisted.state == "MFA_REQUIRED") {
            throw BadRequestException(ICloudApiException(409).message.orEmpty())
        }
        val client = clients.computeIfAbsent(accountId) { open(persisted) }
        synchronized(client) {
            log.debug("iCloud 账号操作 accountId={} clientId={} verifying={}", accountId, client.credentials.clientId, verifying)
            try {
                val result = action(client)
                if (!client.mfaRequired) alerted.remove(accountId)
                persist(account, client, if (client.mfaRequired) "MFA_REQUIRED" else "READY")
                return result
            } catch (e: ICloudApiException) {
                log.warn("iCloud 账号操作失败 accountId={} clientId={} verifying={} status={} serverCode={}",
                    accountId, client.credentials.clientId, verifying, e.status, e.serverCode)
                val state = when {
                    verifying || e.status == 409 -> "MFA_REQUIRED"
                    e.status == 401 -> "SESSION_EXPIRED"
                    else -> null
                }
                persist(account, client, state ?: mapper.readValue<ICloudCredentials>(account.credentials).state)
                if (state != null && !verifying && alerted.add(accountId)) {
                    try {
                        notifications.sendAccountVerificationRequired(account)
                    } catch (_: Exception) {
                    }
                }
                throw BadRequestException(e.message.orEmpty())
            }
        }
    }

    @Synchronized fun forget(accountId: Long) {
        clients.remove(accountId)
        alerted.remove(accountId)
    }

    private fun open(credentials: ICloudCredentials): ICloudClient {
        val base = icloudApi.baseUrl()
        val endpoints = if (base.isEmpty()) ICloudClient.Endpoints.forDomain(credentials.domain)
        else ICloudClient.Endpoints("$base/appleauth/auth", "$base/setup/ws/1", base)
        return ICloudClient(credentials, endpoints)
    }

    @Synchronized fun delete(accountId: Long) {
        val client = clients[accountId]
        fun deleteAccount() {
            sql.deleteById(ProviderAccount::class, accountId)
            forget(accountId)
        }
        if (client == null) deleteAccount() else synchronized(client) { deleteAccount() }
    }

    private fun persist(account: ProviderAccount, client: ICloudClient, state: String) {
        val previousState = mapper.readValue<ICloudCredentials>(account.credentials).state
        if (previousState != state) log.info("iCloud 状态变更 accountId={} from={} to={}", account.id, previousState, state)
        val credentials = mapper.writeValueAsString(client.credentials.copy(state = state))
        if (mapper.readTree(account.credentials) == mapper.readTree(credentials)) return
        sql.saveCommand(ProviderAccount {
            id = account.id
            this.credentials = credentials
        }, SaveMode.UPDATE_ONLY).execute()
    }
}

data class ICloudLoginInput(val appleId: String, val password: String = "", val domain: String = "com", val nickname: String = "", val accountId: Long? = null)
data class ICloudVerifyInput(val code: String)
data class ICloudAccountStatus(val accountId: Long, val state: String, val domain: String)
