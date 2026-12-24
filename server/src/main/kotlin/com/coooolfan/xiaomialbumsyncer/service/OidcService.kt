package com.coooolfan.xiaomialbumsyncer.service

import cn.dev33.satoken.stp.StpUtil
import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.model.OidcBinding
import com.coooolfan.xiaomialbumsyncer.model.OidcConfig
import com.coooolfan.xiaomialbumsyncer.model.OidcState
import com.coooolfan.xiaomialbumsyncer.model.SystemConfig
import com.coooolfan.xiaomialbumsyncer.model.createdAt
import com.coooolfan.xiaomialbumsyncer.model.email
import com.coooolfan.xiaomialbumsyncer.model.expiresAt
import com.coooolfan.xiaomialbumsyncer.model.id
import com.coooolfan.xiaomialbumsyncer.model.issuer
import com.coooolfan.xiaomialbumsyncer.model.lastUsedAt
import com.coooolfan.xiaomialbumsyncer.model.name
import com.coooolfan.xiaomialbumsyncer.model.oidcConfig
import com.coooolfan.xiaomialbumsyncer.model.oidcLoginEnabled
import com.coooolfan.xiaomialbumsyncer.model.subject
import com.coooolfan.xiaomialbumsyncer.model.username
import com.coooolfan.xiaomialbumsyncer.oidc.OidcClient
import com.coooolfan.xiaomialbumsyncer.oidc.OidcDiscoveryDocument
import com.coooolfan.xiaomialbumsyncer.oidc.OidcVerifiedIdentity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.desc
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.babyfish.jimmer.sql.kt.ast.expression.lt
import org.noear.solon.annotation.Managed
import org.noear.solon.core.handle.Context
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

@Managed
class OidcService(
    private val sql: KSqlClient,
    private val systemConfigService: SystemConfigService,
    private val authPolicyService: AuthPolicyService,
    private val oidcClient: OidcClient,
) {
    private val log = LoggerFactory.getLogger(OidcService::class.java)
    private val secureRandom = SecureRandom()

    fun getConfig(): OidcConfigView {
        val cfg = loadSystemConfig().oidcConfig
        return OidcConfigView(
            displayName = cfg.displayName.ifBlank { OidcConfig.DEFAULT_DISPLAY_NAME },
            issuerUrl = cfg.issuerUrl,
            clientId = cfg.clientId,
            hasClientSecret = cfg.clientSecret.isNotBlank(),
            scopes = cfg.scopes.ifBlank { OidcConfig.DEFAULT_SCOPES },
            redirectUri = cfg.redirectUri,
        )
    }

    fun updateConfig(request: OidcConfigUpdateRequest): OidcConfigView {
        val existing = loadSystemConfig().oidcConfig

        val normalizedIssuer = if (request.issuerUrl.isBlank()) {
            ""
        } else {
            val normalized = OidcConfig.normalizeIssuerUrl(request.issuerUrl)
            validateHttpUrl(normalized, "Issuer URL")
            normalized
        }

        val redirectUri = request.redirectUri.trim()
        if (redirectUri.isNotEmpty()) {
            validateHttpUrl(redirectUri, "回调地址 (Redirect URI)")
            if ('#' in redirectUri) {
                throw BadRequestException("回调地址不能包含 # 片段标识")
            }
        }

        val nextConfig = OidcConfig(
            displayName = request.displayName.trim().ifEmpty { OidcConfig.DEFAULT_DISPLAY_NAME },
            issuerUrl = normalizedIssuer,
            clientId = request.clientId.trim(),
            clientSecret = request.clientSecret?.trim() ?: existing.clientSecret,
            scopes = if (request.scopes.isBlank()) OidcConfig.DEFAULT_SCOPES else OidcClient.normalizeScopes(request.scopes),
            redirectUri = redirectUri,
        )

        val shouldDisableOidc = authPolicyService.validateOidcChange(
            oidcConfigured = nextConfig.isConfigured(),
            matchingBindings = authPolicyService.countMatchingOidcBindings(nextConfig),
            message = "无法修改或清空 OIDC 配置：变更后当前 OIDC 绑定不再匹配且无其他可用登录方式，请先启用密码登录或注册 Passkey",
        )

        sql.executeUpdate(SystemConfig::class) {
            set(table.oidcConfig, nextConfig)
            if (shouldDisableOidc) {
                set(table.oidcLoginEnabled, false)
            }
            where(table.id eq SystemConfigService.CONFIG_ID)
        }

        return getConfig()
    }

    fun testDiscovery(request: OidcDiscoveryTestRequest): OidcDiscoveryTestResponse {
        val doc = fetchDiscovery(request.issuerUrl, forceRefresh = true, fallbackMessage = "无法连接 OIDC 提供商")
        return OidcDiscoveryTestResponse(issuer = doc.issuer)
    }

    fun listBindings(): List<OidcBindingInfo> {
        val currentIssuer = loadSystemConfig().oidcConfig.normalizedIssuerUrl()
        return sql.executeQuery(OidcBinding::class) {
            orderBy(table.createdAt.desc(), table.id.desc())
            select(table)
        }.map { binding ->
            OidcBindingInfo(
                id = binding.id,
                issuer = binding.issuer,
                subject = binding.subject,
                name = binding.name,
                email = binding.email,
                username = binding.username,
                createdAt = binding.createdAt,
                lastUsedAt = binding.lastUsedAt,
                matchesCurrentIssuer = currentIssuer.isNotEmpty() && binding.issuer == currentIssuer,
            )
        }
    }

    fun renameBinding(bindingId: Long, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            throw BadRequestException("绑定名称不能为空")
        }
        val rows = sql.executeUpdate(OidcBinding::class) {
            set(table.name, trimmed)
            where(table.id eq bindingId)
        }
        if (rows == 0) {
            throw BadRequestException("OIDC 绑定记录不存在: $bindingId")
        }
    }

    fun deleteBinding(bindingId: Long) {
        val existing = sql.findById(OidcBinding::class, bindingId)
            ?: throw BadRequestException("OIDC 绑定记录不存在: $bindingId")

        val oidcConfig = loadSystemConfig().oidcConfig
        val currentIssuer = oidcConfig.normalizedIssuerUrl()
        val matchingCount = authPolicyService.countMatchingOidcBindings(oidcConfig)
        val remainingMatching = if (currentIssuer.isNotEmpty() && existing.issuer == currentIssuer) {
            (matchingCount - 1L).coerceAtLeast(0L)
        } else {
            matchingCount
        }

        val shouldDisableOidc = authPolicyService.validateOidcChange(
            oidcConfigured = oidcConfig.isConfigured(),
            matchingBindings = remainingMatching,
            message = "无法解绑最后一个 OIDC 账号：解绑后将没有任何可用的登录方式，请先启用密码登录或注册 Passkey",
        )
        sql.deleteById(OidcBinding::class, bindingId)

        if (shouldDisableOidc) {
            sql.executeUpdate(SystemConfig::class) {
                set(table.oidcLoginEnabled, false)
                where(table.id eq SystemConfigService.CONFIG_ID)
            }
        }
    }

    fun startBind(request: OidcBindStartRequest): OidcAuthorizeResponse {
        if (!systemConfigService.isInit()) {
            throw IllegalStateException("System is not initialized")
        }

        val config = loadSystemConfig().oidcConfig
        if (!config.isConfigured()) {
            throw BadRequestException("请先保存有效的 OIDC Issuer URL 和 Client ID")
        }

        // 第一次绑定 OIDC 账号时，需要校验当前登录密码（与 Passkey 注册保持一致）
        if (authPolicyService.countAllOidcBindings() == 0L) {
            val password = request.password
            if (password.isNullOrEmpty()) {
                throw BadRequestException("首次绑定 OIDC 账号需要输入当前登录密码")
            }
            systemConfigService.verifyPassword(password)
        }

        val tokenValue = StpUtil.getTokenValue()
            ?: throw BadRequestException("当前登录会话无效，请重新登录后重试")
        val authUrl = createStateAndAuthorizationUrl(
            flow = FLOW_BIND,
            config = config,
            discovery = fetchDiscovery(config.issuerUrl),
            redirectUri = resolveRedirectUri(config),
            bindingName = request.name?.trim()?.takeIf { it.isNotEmpty() },
            sessionTokenHash = sha256Hex(tokenValue),
        )
        return OidcAuthorizeResponse(authorizationUrl = authUrl)
    }

    fun startLogin(): OidcAuthorizeResponse {
        if (!systemConfigService.isInit()) {
            throw IllegalStateException("System is not initialized")
        }
        val sys = loadSystemConfig()
        if (!sys.oidcLoginEnabled) {
            throw BadRequestException("OIDC 登录未启用")
        }
        val config = sys.oidcConfig
        if (!config.isConfigured()) {
            throw BadRequestException("OIDC 配置不完整")
        }
        if (authPolicyService.countMatchingOidcBindings(config) <= 0L) {
            throw BadRequestException("当前提供商尚未绑定任何 OIDC 账号")
        }

        val authUrl = createStateAndAuthorizationUrl(
            flow = FLOW_LOGIN,
            config = config,
            discovery = fetchDiscovery(config.issuerUrl),
            redirectUri = resolveRedirectUri(config),
            bindingName = null,
            sessionTokenHash = null,
        )
        return OidcAuthorizeResponse(authorizationUrl = authUrl)
    }

    fun handleCallback(
        code: String?,
        stateId: String?,
        error: String?,
        errorDescription: String?,
    ): String {
        if (stateId.isNullOrBlank()) {
            return errorRedirect(false, "invalid_state")
        }

        val stateRecord = sql.findById(OidcState::class, stateId)
            ?: return errorRedirect(false, "invalid_state")

        // 一次性消费，防止重放攻击
        sql.deleteById(OidcState::class, stateId)

        val isBind = stateRecord.flow == FLOW_BIND
        if (stateRecord.expiresAt < System.currentTimeMillis()) {
            return errorRedirect(isBind, "state_expired")
        }

        if (!error.isNullOrBlank()) {
            val detail = errorDescription?.takeIf { it.isNotBlank() }?.let { "$error: $it" } ?: error
            log.warn("OIDC 回调收到提供商错误 (flow={}): {}", stateRecord.flow, detail)
            return errorRedirect(isBind, "provider_error", detail)
        }

        if (code.isNullOrBlank()) {
            return errorRedirect(isBind, "missing_code")
        }

        val sys = loadSystemConfig()
        if (isBind) {
            if (!StpUtil.isLogin()) {
                return errorRedirect(true, "session_expired")
            }
            val currentToken = StpUtil.getTokenValue()
            if (currentToken.isNullOrBlank() || sha256Hex(currentToken) != stateRecord.sessionTokenHash) {
                log.warn("OIDC 绑定回调会话校验失败")
                return errorRedirect(true, "session_mismatch")
            }
        } else if (!sys.oidcLoginEnabled) {
            return errorRedirect(false, "disabled")
        }

        val config = sys.oidcConfig
        if (!config.isConfigured()) {
            return errorRedirect(isBind, "not_configured")
        }

        val identity = try {
            val discovery = oidcClient.fetchDiscovery(config.issuerUrl)
            val tokens = oidcClient.exchangeCode(
                discovery = discovery,
                config = config,
                code = code,
                redirectUri = stateRecord.redirectUri,
                codeVerifier = stateRecord.codeVerifier,
            )
            oidcClient.verifyIdToken(
                discovery = discovery,
                config = config,
                idToken = tokens.idToken,
                expectedNonce = stateRecord.nonce,
                accessToken = tokens.accessToken,
            )
        } catch (e: Exception) {
            log.warn("OIDC 回调验证失败 (flow={}): {}", stateRecord.flow, e.message)
            return errorRedirect(isBind, "verification_failed", e.message ?: "verification_failed")
        }

        return if (isBind) {
            completeBind(identity, stateRecord.bindingName)
        } else {
            completeLogin(identity)
        }
    }

    private fun completeBind(identity: OidcVerifiedIdentity, preferredName: String?): String {
        val now = System.currentTimeMillis()
        val existing = findBinding(identity.issuer, identity.subject)
        val displayName = preferredName
            ?: identity.name
            ?: identity.username
            ?: identity.email
            ?: identity.subject

        if (existing != null) {
            sql.executeUpdate(OidcBinding::class) {
                if (preferredName != null) {
                    set(table.name, preferredName)
                }
                set(table.email, identity.email ?: existing.email)
                set(table.username, identity.username ?: existing.username)
                where(table.id eq existing.id)
            }
            return "/#/dashboard/setting?section=oidc&oidcBind=updated"
        }

        sql.saveCommand(OidcBinding {
            issuer = identity.issuer
            subject = identity.subject
            name = displayName
            email = identity.email
            username = identity.username
            createdAt = now
            lastUsedAt = null
        }, SaveMode.INSERT_ONLY).execute()

        return "/#/dashboard/setting?section=oidc&oidcBind=success"
    }

    private fun completeLogin(identity: OidcVerifiedIdentity): String {
        val binding = findBinding(identity.issuer, identity.subject)
        if (binding == null) {
            log.warn("拒绝未绑定的 OIDC 身份登录: issuer={}, subject={}", identity.issuer, identity.subject)
            return errorRedirect(false, "unbound")
        }

        val now = System.currentTimeMillis()
        sql.executeUpdate(OidcBinding::class) {
            set(table.lastUsedAt, now)
            if (identity.email != null) {
                set(table.email, identity.email)
            }
            if (identity.username != null) {
                set(table.username, identity.username)
            }
            where(table.id eq binding.id)
        }

        StpUtil.login(0)
        return "/#/dashboard/schedule"
    }

    private fun fetchDiscovery(
        issuerUrl: String,
        forceRefresh: Boolean = false,
        fallbackMessage: String = "无法获取 OIDC 提供商配置",
    ): OidcDiscoveryDocument = try {
        oidcClient.fetchDiscovery(issuerUrl, forceRefresh)
    } catch (e: BadRequestException) {
        throw e
    } catch (e: Exception) {
        throw BadRequestException(e.message ?: fallbackMessage)
    }

    private fun findBinding(issuer: String, subject: String): OidcBinding? =
        sql.executeQuery(OidcBinding::class) {
            where(table.issuer eq issuer)
            where(table.subject eq subject)
            select(table)
        }.firstOrNull()

    private fun createStateAndAuthorizationUrl(
        flow: String,
        config: OidcConfig,
        discovery: OidcDiscoveryDocument,
        redirectUri: String,
        bindingName: String?,
        sessionTokenHash: String?,
    ): String {
        val now = System.currentTimeMillis()
        sql.executeDelete(OidcState::class) {
            where(table.expiresAt lt now)
        }

        val stateId = randomBase64Url(32)
        val nonce = randomBase64Url(32)
        val codeVerifier = randomBase64Url(48)

        sql.saveCommand(OidcState {
            id = stateId
            this.flow = flow
            this.nonce = nonce
            this.codeVerifier = codeVerifier
            this.redirectUri = redirectUri
            this.bindingName = bindingName
            this.sessionTokenHash = sessionTokenHash
            createdAt = now
            expiresAt = now + STATE_TIMEOUT_MS
        }, SaveMode.INSERT_ONLY).execute()

        return oidcClient.buildAuthorizationUrl(
            discovery = discovery,
            config = config,
            redirectUri = redirectUri,
            state = stateId,
            nonce = nonce,
            codeVerifier = codeVerifier,
        )
    }

    private fun resolveRedirectUri(config: OidcConfig): String =
        config.redirectUri.trim().ifEmpty { deriveRedirectUriFromContext() }

    private fun deriveRedirectUriFromContext(): String {
        val ctx = Context.current() ?: return "http://localhost:8080$CALLBACK_PATH"
        val scheme = ctx.header("X-Forwarded-Proto")
            ?.substringBefore(',')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: ctx.uri()?.scheme
            ?: if (ctx.isSecure) "https" else "http"
        val host = ctx.header("X-Forwarded-Host")
            ?.substringBefore(',')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: ctx.header("Host")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "localhost:8080"
        return "$scheme://$host$CALLBACK_PATH"
    }

    private fun validateHttpUrl(value: String, fieldName: String) {
        value.toHttpUrlOrNull() ?: throw BadRequestException("$fieldName 格式无效")
    }

    private fun loadSystemConfig(): SystemConfig =
        sql.findOneById(SystemConfig::class, SystemConfigService.CONFIG_ID)

    private fun randomBase64Url(numBytes: Int): String =
        ByteArray(numBytes).also(secureRandom::nextBytes)
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .let(HexFormat.of()::formatHex)

    private fun errorRedirect(isBind: Boolean, code: String, detail: String? = null): String {
        val base = if (isBind) "/#/dashboard/setting?section=oidc&oidcBindError=" else "/#/?oidcError="
        val detailKey = if (isBind) "oidcBindErrorDetail" else "oidcErrorDetail"
        val suffix = detail?.takeIf { it.isNotBlank() }
            ?.let { "&$detailKey=${URLEncoder.encode(it.take(200), StandardCharsets.UTF_8)}" }
            .orEmpty()
        return "$base${URLEncoder.encode(code, StandardCharsets.UTF_8)}$suffix"
    }

    companion object {
        const val CALLBACK_PATH = "/api/oidc/callback"
        private const val FLOW_LOGIN = "LOGIN"
        private const val FLOW_BIND = "BIND"
        private const val STATE_TIMEOUT_MS = 10 * 60 * 1000L
    }
}

data class OidcConfigView(
    val displayName: String,
    val issuerUrl: String,
    val clientId: String,
    val hasClientSecret: Boolean,
    val scopes: String,
    val redirectUri: String,
)

data class OidcConfigUpdateRequest(
    val displayName: String,
    val issuerUrl: String,
    val clientId: String,
    val clientSecret: String?,
    val scopes: String,
    val redirectUri: String,
)

data class OidcDiscoveryTestRequest(
    val issuerUrl: String,
)

data class OidcDiscoveryTestResponse(
    val issuer: String,
)

data class OidcBindingInfo(
    val id: Long,
    val issuer: String,
    val subject: String,
    val name: String,
    val email: String?,
    val username: String?,
    val createdAt: Long,
    val lastUsedAt: Long?,
    val matchesCurrentIssuer: Boolean,
)

data class OidcBindStartRequest(
    val password: String?,
    val name: String?,
)

data class OidcBindingRenameRequest(
    val name: String,
)

data class OidcAuthorizeResponse(
    val authorizationUrl: String,
)
