package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import com.coooolfan.xiaomialbumsyncer.model.OidcBinding
import com.coooolfan.xiaomialbumsyncer.model.OidcConfig
import com.coooolfan.xiaomialbumsyncer.model.PasskeyCredential
import com.coooolfan.xiaomialbumsyncer.model.SystemConfig
import com.coooolfan.xiaomialbumsyncer.model.id
import com.coooolfan.xiaomialbumsyncer.model.issuer
import com.coooolfan.xiaomialbumsyncer.model.oidcLoginEnabled
import com.coooolfan.xiaomialbumsyncer.model.passkeyLoginEnabled
import com.coooolfan.xiaomialbumsyncer.model.passwordLoginEnabled
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.noear.solon.annotation.Managed

@Managed
class AuthPolicyService(
    private val sql: KSqlClient,
    private val systemConfigService: SystemConfigService,
    private val runtimeConfig: AppRuntimeConfig,
) {
    fun getAuthMethods(): AuthMethodsResponse {
        if (runtimeConfig.isGatewayAuth) {
            return AuthMethodsResponse(
                init = true,
                passwordEnabled = false,
                passwordForcedByEnv = false,
                passkeyEnabled = false,
                passkeyAvailable = false,
                oidcAvailable = false,
                oidcDisplayName = OidcConfig.DEFAULT_DISPLAY_NAME,
                platform = runtimeConfig.platform.wireValue,
                gatewayAuth = true,
            )
        }

        val forcedByEnv = systemConfigService.isForceAllowPasswordLogin()
        if (!systemConfigService.isInit()) {
            return AuthMethodsResponse(
                init = false,
                passwordEnabled = true,
                passwordForcedByEnv = forcedByEnv,
                passkeyEnabled = false,
                passkeyAvailable = false,
                oidcAvailable = false,
                oidcDisplayName = OidcConfig.DEFAULT_DISPLAY_NAME,
                platform = runtimeConfig.platform.wireValue,
                gatewayAuth = false,
            )
        }

        val config = loadSystemConfig()
        val matchingOidcBindings = countMatchingOidcBindings(config.oidcConfig)

        return AuthMethodsResponse(
            init = true,
            passwordEnabled = config.passwordLoginEnabled || forcedByEnv,
            passwordForcedByEnv = forcedByEnv && !config.passwordLoginEnabled,
            passkeyEnabled = config.passkeyLoginEnabled,
            passkeyAvailable = config.passkeyLoginEnabled && countPasskeys() > 0,
            oidcAvailable = config.oidcLoginEnabled && config.oidcConfig.isConfigured() && matchingOidcBindings > 0,
            oidcDisplayName = config.oidcConfig.displayName.trim().ifEmpty { OidcConfig.DEFAULT_DISPLAY_NAME },
            platform = runtimeConfig.platform.wireValue,
            gatewayAuth = false,
        )
    }

    fun getAuthSettings(): AuthSettingsResponse {
        val config = loadSystemConfig()
        return AuthSettingsResponse(
            passwordLoginEnabled = config.passwordLoginEnabled,
            passwordForcedByEnv = systemConfigService.isForceAllowPasswordLogin(),
            passkeyLoginEnabled = config.passkeyLoginEnabled,
            oidcLoginEnabled = config.oidcLoginEnabled,
            oidcConfigured = config.oidcConfig.isConfigured(),
            oidcBindingCount = countMatchingOidcBindings(config.oidcConfig),
        )
    }

    fun updateAuthSettings(request: AuthSettingsUpdateRequest): AuthSettingsResponse {
        val config = loadSystemConfig()
        val oidcReady = config.oidcConfig.isConfigured() && countMatchingOidcBindings(config.oidcConfig) > 0

        if (request.oidcLoginEnabled && !oidcReady) {
            throw BadRequestException("请先完成 OIDC 配置并至少绑定一个匹配当前提供商的账号，再启用 OIDC 登录")
        }

        ensureAtLeastOneUsableMethod(
            passwordUsable = request.passwordLoginEnabled,
            passkeyUsable = request.passkeyLoginEnabled && countPasskeys() > 0,
            oidcUsable = request.oidcLoginEnabled && oidcReady,
        )

        sql.executeUpdate(SystemConfig::class) {
            set(table.passwordLoginEnabled, request.passwordLoginEnabled)
            set(table.passkeyLoginEnabled, request.passkeyLoginEnabled)
            set(table.oidcLoginEnabled, request.oidcLoginEnabled)
            where(table.id eq SystemConfigService.CONFIG_ID)
        }

        return getAuthSettings()
    }

    fun isPasskeyLoginEnabled(): Boolean =
        systemConfigService.isInit() && loadSystemConfig().passkeyLoginEnabled

    fun assertCanDeletePasskey(remainingPasskeyCount: Long) {
        val config = loadSystemConfig()
        ensureAtLeastOneUsableMethod(
            passwordUsable = config.passwordLoginEnabled,
            passkeyUsable = config.passkeyLoginEnabled && remainingPasskeyCount > 0,
            oidcUsable = config.oidcLoginEnabled && config.oidcConfig.isConfigured() && countMatchingOidcBindings(config.oidcConfig) > 0,
            message = "无法删除最后一个 Passkey：删除后将没有任何可用的登录方式，请先启用密码登录或绑定 OIDC",
        )
    }

    /**
     * 校验变更 OIDC 配置或绑定后是否仍保留至少一种可用登录方式。
     * 若变更后 OIDC 不再可用且当前已开启 OIDC 登录，返回 true 表示需要同步关闭 OIDC 登录开关。
     */
    fun validateOidcChange(oidcConfigured: Boolean, matchingBindings: Long, message: String): Boolean {
        val config = loadSystemConfig()
        val oidcReady = oidcConfigured && matchingBindings > 0
        ensureAtLeastOneUsableMethod(
            passwordUsable = config.passwordLoginEnabled,
            passkeyUsable = config.passkeyLoginEnabled && countPasskeys() > 0,
            oidcUsable = config.oidcLoginEnabled && oidcReady,
            message = message,
        )
        return config.oidcLoginEnabled && !oidcReady
    }

    fun countPasskeys(): Long = sql.executeQuery(PasskeyCredential::class) { selectCount() }[0]

    fun countAllOidcBindings(): Long = sql.executeQuery(OidcBinding::class) { selectCount() }[0]

    fun countMatchingOidcBindings(oidcConfig: OidcConfig): Long {
        if (!oidcConfig.isConfigured()) return 0L
        val normalizedIssuer = oidcConfig.normalizedIssuerUrl()
        return sql.executeQuery(OidcBinding::class) {
            where(table.issuer eq normalizedIssuer)
            selectCount()
        }[0]
    }

    private fun loadSystemConfig(): SystemConfig =
        sql.findOneById(SystemConfig::class, SystemConfigService.CONFIG_ID)

    private fun ensureAtLeastOneUsableMethod(
        passwordUsable: Boolean,
        passkeyUsable: Boolean,
        oidcUsable: Boolean,
        message: String = "至少需要保留一种已配置且可用的登录方式",
    ) {
        if (!passwordUsable && !passkeyUsable && !oidcUsable) {
            throw BadRequestException(message)
        }
    }
}

data class AuthMethodsResponse(
    val init: Boolean,
    val passwordEnabled: Boolean,
    val passwordForcedByEnv: Boolean,
    val passkeyEnabled: Boolean,
    val passkeyAvailable: Boolean,
    val oidcAvailable: Boolean,
    val oidcDisplayName: String,
    val platform: String = AppPlatform.STANDALONE.wireValue,
    val gatewayAuth: Boolean = false,
)

data class AuthSettingsResponse(
    val passwordLoginEnabled: Boolean,
    val passwordForcedByEnv: Boolean,
    val passkeyLoginEnabled: Boolean,
    val oidcLoginEnabled: Boolean,
    val oidcConfigured: Boolean,
    val oidcBindingCount: Long,
)

data class AuthSettingsUpdateRequest(
    val passwordLoginEnabled: Boolean,
    val passkeyLoginEnabled: Boolean,
    val oidcLoginEnabled: Boolean,
)
