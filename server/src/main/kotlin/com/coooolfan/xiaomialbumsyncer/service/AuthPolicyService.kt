package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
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
) {
    fun getAuthMethods(): AuthMethodsResponse {
        val forcedByEnv = systemConfigService.isForceAllowPasswordLogin()
        if (!systemConfigService.isInit()) {
            return AuthMethodsResponse(
                init = false,
                passwordEnabled = true,
                passwordForcedByEnv = forcedByEnv,
                passkeyEnabled = false,
                passkeyAvailable = false,
                oidcEnabled = false,
                oidcAvailable = false,
                oidcDisplayName = OidcConfig.DEFAULT_DISPLAY_NAME,
            )
        }

        val config = loadSystemConfig()
        val passkeyCount = countPasskeys()
        val matchingOidcBindings = countMatchingOidcBindings(config.oidcConfig)
        val oidcConfigured = config.oidcConfig.isConfigured()

        val passwordEnabled = config.passwordLoginEnabled || forcedByEnv
        val passkeyEnabled = config.passkeyLoginEnabled
        val passkeyAvailable = passkeyEnabled && passkeyCount > 0
        val oidcEnabled = config.oidcLoginEnabled
        val oidcAvailable = oidcEnabled && oidcConfigured && matchingOidcBindings > 0
        val displayName = config.oidcConfig.displayName.trim().ifEmpty { OidcConfig.DEFAULT_DISPLAY_NAME }

        return AuthMethodsResponse(
            init = true,
            passwordEnabled = passwordEnabled,
            passwordForcedByEnv = forcedByEnv && !config.passwordLoginEnabled,
            passkeyEnabled = passkeyEnabled,
            passkeyAvailable = passkeyAvailable,
            oidcEnabled = oidcEnabled,
            oidcAvailable = oidcAvailable,
            oidcDisplayName = displayName,
        )
    }

    fun getAuthSettings(): AuthSettingsResponse {
        val config = loadSystemConfig()
        val passkeyCount = countPasskeys()
        val oidcConfigured = config.oidcConfig.isConfigured()
        val matchingOidcBindings = countMatchingOidcBindings(config.oidcConfig)
        val totalOidcBindings = countAllOidcBindings()

        return AuthSettingsResponse(
            passwordLoginEnabled = config.passwordLoginEnabled,
            passwordForcedByEnv = systemConfigService.isForceAllowPasswordLogin(),
            passkeyLoginEnabled = config.passkeyLoginEnabled,
            passkeyCount = passkeyCount,
            oidcLoginEnabled = config.oidcLoginEnabled,
            oidcConfigured = oidcConfigured,
            oidcBindingCount = matchingOidcBindings,
            totalOidcBindingCount = totalOidcBindings,
        )
    }

    fun updateAuthSettings(request: AuthSettingsUpdateRequest): AuthSettingsResponse {
        val config = loadSystemConfig()
        val passkeyCount = countPasskeys()
        val oidcConfigured = config.oidcConfig.isConfigured()
        val matchingOidcBindings = countMatchingOidcBindings(config.oidcConfig)

        if (request.oidcLoginEnabled && (!oidcConfigured || matchingOidcBindings <= 0)) {
            throw BadRequestException("请先完成 OIDC 配置并至少绑定一个匹配当前提供商的账号，再启用 OIDC 登录")
        }

        ensureAtLeastOneUsableMethod(
            passwordEnabled = request.passwordLoginEnabled,
            passkeyEnabled = request.passkeyLoginEnabled,
            passkeyCount = passkeyCount,
            oidcEnabled = request.oidcLoginEnabled,
            oidcConfigured = oidcConfigured,
            matchingOidcBindings = matchingOidcBindings,
        )

        sql.executeUpdate(SystemConfig::class) {
            set(table.passwordLoginEnabled, request.passwordLoginEnabled)
            set(table.passkeyLoginEnabled, request.passkeyLoginEnabled)
            set(table.oidcLoginEnabled, request.oidcLoginEnabled)
            where(table.id eq SystemConfigService.CONFIG_ID)
        }

        return getAuthSettings()
    }

    fun isPasskeyLoginEnabled(): Boolean {
        if (!systemConfigService.isInit()) return false
        return loadSystemConfig().passkeyLoginEnabled
    }

    fun isOidcLoginEnabled(): Boolean {
        if (!systemConfigService.isInit()) return false
        return loadSystemConfig().oidcLoginEnabled
    }

    fun assertCanDeletePasskey(remainingPasskeyCount: Long) {
        val config = loadSystemConfig()
        val matchingOidcBindings = countMatchingOidcBindings(config.oidcConfig)
        ensureAtLeastOneUsableMethod(
            passwordEnabled = config.passwordLoginEnabled,
            passkeyEnabled = config.passkeyLoginEnabled,
            passkeyCount = remainingPasskeyCount,
            oidcEnabled = config.oidcLoginEnabled,
            oidcConfigured = config.oidcConfig.isConfigured(),
            matchingOidcBindings = matchingOidcBindings,
            message = "无法删除最后一个 Passkey：删除后将没有任何可用的登录方式，请先启用密码登录或绑定 OIDC",
        )
    }

    /**
     * 校验删除 OIDC 绑定后是否仍保留至少一种可用登录方式。
     * 若删除后匹配当前提供商的绑定数归零且当前已开启 OIDC 登录，返回 true 表示需要同步关闭 OIDC 登录开关。
     */
    fun validateOidcBindingDeletion(remainingMatchingBindings: Long): Boolean {
        val config = loadSystemConfig()
        val passkeyCount = countPasskeys()
        val willDisableOidc = config.oidcLoginEnabled && remainingMatchingBindings <= 0
        val nextOidcEnabled = if (willDisableOidc) false else config.oidcLoginEnabled

        ensureAtLeastOneUsableMethod(
            passwordEnabled = config.passwordLoginEnabled,
            passkeyEnabled = config.passkeyLoginEnabled,
            passkeyCount = passkeyCount,
            oidcEnabled = nextOidcEnabled,
            oidcConfigured = config.oidcConfig.isConfigured(),
            matchingOidcBindings = remainingMatchingBindings,
            message = "无法解绑最后一个 OIDC 账号：解绑后将没有任何可用的登录方式，请先启用密码登录或注册 Passkey",
        )
        return willDisableOidc
    }

    /**
     * 校验更新 OIDC 配置后是否仍保留至少一种可用登录方式。
     * 若新配置无效或新 Issuer 下暂无绑定且当前已开启 OIDC 登录，返回 true 表示需要同步关闭 OIDC 登录开关。
     */
    fun validateOidcConfigUpdate(newConfig: OidcConfig): Boolean {
        val config = loadSystemConfig()
        val passkeyCount = countPasskeys()
        val newConfigured = newConfig.isConfigured()
        val matchingBindings = countMatchingOidcBindings(newConfig)
        val willDisableOidc = config.oidcLoginEnabled && (!newConfigured || matchingBindings <= 0)
        val nextOidcEnabled = if (willDisableOidc) false else config.oidcLoginEnabled

        ensureAtLeastOneUsableMethod(
            passwordEnabled = config.passwordLoginEnabled,
            passkeyEnabled = config.passkeyLoginEnabled,
            passkeyCount = passkeyCount,
            oidcEnabled = nextOidcEnabled,
            oidcConfigured = newConfigured,
            matchingOidcBindings = matchingBindings,
            message = "无法修改或清空 OIDC 配置：变更后当前 OIDC 绑定不再匹配且无其他可用登录方式，请先启用密码登录或注册 Passkey",
        )
        return willDisableOidc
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
        passwordEnabled: Boolean,
        passkeyEnabled: Boolean,
        passkeyCount: Long,
        oidcEnabled: Boolean,
        oidcConfigured: Boolean,
        matchingOidcBindings: Long,
        message: String = "至少需要保留一种已配置且可用的登录方式",
    ) {
        val passwordUsable = passwordEnabled
        val passkeyUsable = passkeyEnabled && passkeyCount > 0
        val oidcUsable = oidcEnabled && oidcConfigured && matchingOidcBindings > 0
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
    val oidcEnabled: Boolean,
    val oidcAvailable: Boolean,
    val oidcDisplayName: String,
)

data class AuthSettingsResponse(
    val passwordLoginEnabled: Boolean,
    val passwordForcedByEnv: Boolean,
    val passkeyLoginEnabled: Boolean,
    val passkeyCount: Long,
    val oidcLoginEnabled: Boolean,
    val oidcConfigured: Boolean,
    val oidcBindingCount: Long,
    val totalOidcBindingCount: Long,
)

data class AuthSettingsUpdateRequest(
    val passwordLoginEnabled: Boolean,
    val passkeyLoginEnabled: Boolean,
    val oidcLoginEnabled: Boolean,
)
