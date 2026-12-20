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
        val sys = loadSystemConfig()
        val cfg = sys.oidcConfig
        return OidcConfigView(
            displayName = cfg.displayName.ifBlank { OidcConfig.DEFAULT_DISPLAY_NAME },
            issuerUrl = cfg.issuerUrl,
            clientId = cfg.clientId,
            hasClientSecret = cfg.clientSecret.isNotBlank(),
            scopes = cfg.scopes.ifBlank { OidcConfig.DEFAULT_SCOPES },
            redirectUri = cfg.redirectUri,
            oidcLoginEnabled = sys.oidcLoginEnabled,
            suggestedRedirectUri = deriveRedirectUriFromContext(),
        )
    }

    fun updateConfig(request: OidcConfigUpdateRequest): OidcConfigView {
        val sys = loadSystemConfig()
        val existing = sys.oidcConfig

        val normalizedIssuer = if (request.issuerUrl.isBlank()) {
            ""
        } else {
            val normalized = oidcClient.normalizeIssuerUrl(request.issuerUrl)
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

        val displayName = request.displayName.trim().ifEmpty { OidcConfig.DEFAULT_DISPLAY_NAME }
        val clientId = request.clientId.trim()
        val clientSecret = request.clientSecret?.trim() ?: existing.clientSecret
        val scopes = if (request.scopes.isBlank()) {
            OidcConfig.DEFAULT_SCOPES
        } else {
            OidcClient.normalizeScopes(request.scopes)
        }

        val nextConfig = OidcConfig(
            displayName = displayName,
            issuerUrl = normalizedIssuer,
            clientId = clientId,
            clientSecret = clientSecret,
            scopes = scopes,
            redirectUri = redirectUri,
        )

        val shouldDisableOidc = authPolicyService.validateOidcConfigUpdate(nextConfig)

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
        val doc = try {
            oidcClient.fetchDiscovery(request.issuerUrl, forceRefresh = true)
        } catch (e: BadRequestException) {
            throw e
        } catch (e: Exception) {
            throw BadRequestException(e.message ?: "无法连接 OIDC 提供商")
        }
        return OidcDiscoveryTestResponse(
            issuer = doc.issuer,
            authorizationEndpoint = doc.authorizationEndpoint,
            tokenEndpoint = doc.tokenEndpoint,
            jwksUri = doc.jwksUri,
            userinfoEndpoint = doc.userinfoEndpoint,
        )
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

        val currentIssuer = loadSystemConfig().oidcConfig.normalizedIssuerUrl()
        val matchingCount = authPolicyService.countMatchingOidcBindings(loadSystemConfig().oidcConfig)
        val remainingMatching = if (currentIssuer.isNotEmpty() && existing.issuer == currentIssuer) {
            (matchingCount - 1L).coerceAtLeast(0L)
        } else {
            matchingCount
        }

        val shouldDisableOidc = authPolicyService.validateOidcBindingDeletion(remainingMatching)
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
        val redirectUri = resolveRedirectUri(config)
        val discovery = try {
            oidcClient.fetchDiscovery(config.issuerUrl)
        } catch (e: BadRequestException) {
            throw e
        } catch (e: Exception) {
            throw BadRequestException(e.message ?: "无法获取 OIDC 提供商配置")
        }

        val bindingName = request.name?.trim()?.takeIf { it.isNotEmpty() }
        val authUrl = createStateAndAuthorizationUrl(
            flow = FLOW_BIND,
            config = config,
            discovery = discovery,
            redirectUri = redirectUri,
            bindingName = bindingName,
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

        val redirectUri = resolveRedirectUri(config)
        val discovery = try {
            oidcClient.fetchDiscovery(config.issuerUrl)
        } catch (e: BadRequestException) {
            throw e
        } catch (e: Exception) {
            throw BadRequestException(e.message ?: "无法获取 OIDC 提供商配置")
        }

        val authUrl = createStateAndAuthorizationUrl(
            flow = FLOW_LOGIN,
            config = config,
            discovery = discovery,
            redirectUri = redirectUri,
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
            return loginErrorRedirect("invalid_state")
        }

        val stateRecord = sql.findById(OidcState::class, stateId)
            ?: return loginErrorRedirect("invalid_state")

        // 一次性消费，防止重放攻击
        sql.deleteById(OidcState::class, stateId)

        val isBind = stateRecord.flow == FLOW_BIND
        if (stateRecord.expiresAt < System.currentTimeMillis()) {
            return if (isBind) bindErrorRedirect("state_expired") else loginErrorRedirect("state_expired")
        }

        if (!error.isNullOrBlank()) {
            val detail = errorDescription?.takeIf { it.isNotBlank() }?.let { "$error: $it" } ?: error
            log.warn("OIDC 回调收到提供商错误 (flow={}): {}", stateRecord.flow, detail)
            return if (isBind) bindErrorRedirect("provider_error", detail) else loginErrorRedirect("provider_error", detail)
        }

        if (code.isNullOrBlank()) {
            return if (isBind) bindErrorRedirect("missing_code") else loginErrorRedirect("missing_code")
        }

        if (isBind) {
            if (!StpUtil.isLogin()) {
                return bindErrorRedirect("session_expired")
            }
            val currentToken = StpUtil.getTokenValue()
            if (currentToken.isNullOrBlank() || sha256Hex(currentToken) != stateRecord.sessionTokenHash) {
                log.warn("OIDC 绑定回调会话校验失败")
                return bindErrorRedirect("session_mismatch")
            }
        } else {
            if (!authPolicyService.isOidcLoginEnabled()) {
                return loginErrorRedirect("disabled")
            }
        }

        val sys = loadSystemConfig()
        val config = sys.oidcConfig
        if (!config.isConfigured()) {
            return if (isBind) bindErrorRedirect("not_configured") else loginErrorRedirect("not_configured")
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
            val reason = e.message ?: "verification_failed"
            return if (isBind) bindErrorRedirect("verification_failed", reason) else loginErrorRedirect("verification_failed", reason)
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
            return loginErrorRedirect("unbound")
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
        cleanExpiredStates()

        val stateId = randomBase64Url(32)
        val nonce = randomBase64Url(32)
        val codeVerifier = randomBase64Url(48)
        val now = System.currentTimeMillis()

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

    private fun cleanExpiredStates() {
        val now = System.currentTimeMillis()
        sql.executeDelete(OidcState::class) {
            where(table.expiresAt lt now)
        }
    }

    private fun resolveRedirectUri(config: OidcConfig): String {
        val configured = config.redirectUri.trim()
        if (configured.isNotEmpty()) return configured
        return deriveRedirectUriFromContext()
    }

    private fun deriveRedirectUriFromContext(): String {
        val ctx = Context.current() ?: return "http://localhost:8080$CALLBACK_PATH"
        val forwardedProto = ctx.header("X-Forwarded-Proto")
            ?.substringBefore(',')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val scheme = forwardedProto
            ?: ctx.uri()?.scheme
            ?: if (ctx.isSecure) "https" else "http"
        val forwardedHost = ctx.header("X-Forwarded-Host")
            ?.substringBefore(',')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val host = forwardedHost
            ?: ctx.header("Host")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "localhost:8080"
        return "$scheme://$host$CALLBACK_PATH"
    }

    private fun validateHttpUrl(value: String, fieldName: String) {
        val parsed = value.toHttpUrlOrNull()
            ?: throw BadRequestException("$fieldName 格式无效")
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            throw BadRequestException("$fieldName 仅支持 http 或 https 协议")
        }
    }

    private fun loadSystemConfig(): SystemConfig =
        sql.findOneById(SystemConfig::class, SystemConfigService.CONFIG_ID)

    private fun randomBase64Url(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun loginErrorRedirect(code: String, detail: String? = null): String {
        val encodedCode = urlEncode(code)
        return if (detail.isNullOrBlank()) {
            "/#/?oidcError=$encodedCode"
        } else {
            "/#/?oidcError=$encodedCode&oidcErrorDetail=${urlEncode(detail.take(200))}"
        }
    }

    private fun bindErrorRedirect(code: String, detail: String? = null): String {
        val encodedCode = urlEncode(code)
        return if (detail.isNullOrBlank()) {
            "/#/dashboard/setting?section=oidc&oidcBindError=$encodedCode"
        } else {
            "/#/dashboard/setting?section=oidc&oidcBindError=$encodedCode&oidcBindErrorDetail=${urlEncode(detail.take(200))}"
        }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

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
    val oidcLoginEnabled: Boolean,
    val suggestedRedirectUri: String,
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
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val jwksUri: String,
    val userinfoEndpoint: String?,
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
