package com.coooolfan.xiaomialbumsyncer.platform.fnos

import cn.dev33.satoken.stp.StpUtil
import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.config.UnixSocketBridge
import com.coooolfan.xiaomialbumsyncer.service.SystemConfigService
import org.noear.solon.annotation.Component
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.Filter
import org.noear.solon.core.handle.FilterChain
import org.noear.solon.core.handle.Result
import org.slf4j.LoggerFactory

@Component(index = 10)
class FnosGatewayAuthFilter private constructor(
    private val runtimeConfig: AppRuntimeConfig,
    private val unixSocketBridge: UnixSocketBridge,
    private val ensureInitializedAction: () -> Unit,
    private val ensureLoggedInAction: () -> Unit,
) : Filter, EventListener<AppLoadEndEvent> {

    constructor(
        runtimeConfig: AppRuntimeConfig,
        unixSocketBridge: UnixSocketBridge,
        systemConfigService: SystemConfigService,
    ) : this(
        runtimeConfig = runtimeConfig,
        unixSocketBridge = unixSocketBridge,
        ensureInitializedAction = { systemConfigService.ensureInitializedForGateway() },
        ensureLoggedInAction = {
            if (!StpUtil.isLogin()) {
                StpUtil.login(SystemConfigService.CONFIG_ID)
            }
        },
    )

    @Volatile
    private var gatewayInitialized = false

    override fun onEvent(event: AppLoadEndEvent) {
        if (!runtimeConfig.isFnos) return
        ensureGatewayInitialized()
    }

    override fun doFilter(ctx: Context, chain: FilterChain) {
        if (!runtimeConfig.isFnos) {
            chain.doFilter(ctx)
            return
        }

        if (!unixSocketBridge.isFromUnixSocket(ctx)) {
            log.warn(
                "拒绝非 UDS 网关来源请求: remoteIp={}, remotePort={}, path={}",
                ctx.remoteIp(),
                ctx.remotePort(),
                ctx.pathNew(),
            )
            rejectForbidden(ctx, "仅允许通过飞牛统一网关访问")
            return
        }

        val isAdmin = ctx.header(HEADER_IS_ADMIN)?.trim().equals("true", ignoreCase = true)
        if (!isAdmin) {
            log.warn(
                "拒绝非管理员网关请求: userId={}, username={}, isAdmin={}, path={}",
                ctx.header(HEADER_USER_ID),
                ctx.header(HEADER_USERNAME),
                ctx.header(HEADER_IS_ADMIN),
                ctx.pathNew(),
            )
            rejectForbidden(ctx, "仅飞牛管理员可访问此应用")
            return
        }

        val path = ctx.pathNew()
        val method = ctx.method().uppercase()
        if (isDisabledLocalAuthEndpoint(method, path)) {
            rejectForbidden(ctx, "飞牛原生模式下已禁用本地认证接口")
            return
        }

        if (!gatewayInitialized) {
            ensureGatewayInitialized()
        }

        if (path.startsWith("/api/")) {
            ensureLoggedInAction()
        }

        chain.doFilter(ctx)
    }

    private fun ensureGatewayInitialized() {
        if (gatewayInitialized) return
        synchronized(this) {
            if (gatewayInitialized) return
            ensureInitializedAction()
            gatewayInitialized = true
        }
    }

    private fun rejectForbidden(ctx: Context, message: String) {
        ctx.status(403)
        ctx.returnValue(Result.failure<Any>(403, message))
    }

    companion object {
        private val log = LoggerFactory.getLogger(FnosGatewayAuthFilter::class.java)

        const val HEADER_USER_ID = "X-Trim-Userid"
        const val HEADER_IS_ADMIN = "X-Trim-Isadmin"
        const val HEADER_USERNAME = "X-Trim-Username"

        private val DISABLED_PREFIXES = listOf("/api/token", "/api/passkey", "/api/oidc")
        private val DISABLED_EXACT_PATHS = setOf("/api/system-config/password", "/api/auth/settings")

        internal fun forTest(
            runtimeConfig: AppRuntimeConfig,
            unixSocketBridge: UnixSocketBridge,
            ensureInitializedAction: () -> Unit,
            ensureLoggedInAction: () -> Unit,
        ): FnosGatewayAuthFilter = FnosGatewayAuthFilter(
            runtimeConfig = runtimeConfig,
            unixSocketBridge = unixSocketBridge,
            ensureInitializedAction = ensureInitializedAction,
            ensureLoggedInAction = ensureLoggedInAction,
        )

        fun isDisabledLocalAuthEndpoint(method: String, path: String): Boolean {
            val normalizedPath = path.trimEnd('/').ifEmpty { "/" }
            return DISABLED_PREFIXES.any { normalizedPath == it || normalizedPath.startsWith("$it/") } ||
                normalizedPath in DISABLED_EXACT_PATHS ||
                (normalizedPath == "/api/system-config" && method.equals("POST", ignoreCase = true))
        }
    }
}
