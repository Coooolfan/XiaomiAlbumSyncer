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
class FnosGatewayAuthFilter(
    runtimeConfig: AppRuntimeConfig,
    unixSocketBridge: UnixSocketBridge,
    systemConfigService: SystemConfigService,
) : Filter, EventListener<AppLoadEndEvent> {

    private val guard = FnosGatewayAuthGuard(
        runtimeConfig = runtimeConfig,
        unixSocketBridge = unixSocketBridge,
        ensureInitializedAction = { systemConfigService.ensureInitializedForGateway() },
        ensureLoggedInAction = {
            if (!StpUtil.isLogin()) {
                StpUtil.login(SystemConfigService.CONFIG_ID)
            }
        },
    )

    override fun onEvent(event: AppLoadEndEvent) {
        guard.onStartup()
    }

    override fun doFilter(ctx: Context, chain: FilterChain) {
        guard.doFilter(ctx, chain)
    }

    companion object {
        const val HEADER_USER_ID = "X-Trim-Userid"
        const val HEADER_IS_ADMIN = "X-Trim-Isadmin"
        const val HEADER_USERNAME = "X-Trim-Username"

        fun isDisabledLocalAuthEndpoint(method: String, path: String): Boolean {
            val normalizedPath = path.trimEnd('/').ifEmpty { "/" }
            val upperMethod = method.uppercase()

            if (normalizedPath == "/api/token" || normalizedPath.startsWith("/api/token/")) {
                return true
            }
            if (normalizedPath == "/api/passkey" || normalizedPath.startsWith("/api/passkey/")) {
                return true
            }
            if (normalizedPath == "/api/oidc" || normalizedPath.startsWith("/api/oidc/")) {
                return true
            }
            if (normalizedPath == "/api/system-config" && upperMethod == "POST") {
                return true
            }
            if (normalizedPath == "/api/system-config/password") {
                return true
            }
            if (normalizedPath == "/api/auth/settings") {
                return true
            }
            return false
        }
    }
}

internal class FnosGatewayAuthGuard(
    private val runtimeConfig: AppRuntimeConfig,
    private val unixSocketBridge: UnixSocketBridge,
    private val ensureInitializedAction: () -> Unit,
    private val ensureLoggedInAction: () -> Unit,
) {
    @Volatile
    private var gatewayInitialized = false

    fun onStartup() {
        if (!runtimeConfig.isFnos) return
        ensureGatewayInitialized()
    }

    fun doFilter(ctx: Context, chain: FilterChain) {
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

        val isAdmin = ctx.header(FnosGatewayAuthFilter.HEADER_IS_ADMIN)?.trim().equals("true", ignoreCase = true)
        if (!isAdmin) {
            log.warn(
                "拒绝非管理员网关请求: userId={}, username={}, isAdmin={}, path={}",
                ctx.header(FnosGatewayAuthFilter.HEADER_USER_ID),
                ctx.header(FnosGatewayAuthFilter.HEADER_USERNAME),
                ctx.header(FnosGatewayAuthFilter.HEADER_IS_ADMIN),
                ctx.pathNew(),
            )
            rejectForbidden(ctx, "仅飞牛管理员可访问此应用")
            return
        }

        val path = ctx.pathNew()
        val method = ctx.method().uppercase()
        if (FnosGatewayAuthFilter.isDisabledLocalAuthEndpoint(method, path)) {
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
        private val log = LoggerFactory.getLogger(FnosGatewayAuthGuard::class.java)
    }
}
