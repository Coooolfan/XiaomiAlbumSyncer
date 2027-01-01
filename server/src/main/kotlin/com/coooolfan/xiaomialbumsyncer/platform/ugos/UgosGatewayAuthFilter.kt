package com.coooolfan.xiaomialbumsyncer.platform.ugos

import cn.dev33.satoken.stp.StpUtil
import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.platform.GatewayAuthPolicy
import com.coooolfan.xiaomialbumsyncer.service.SystemConfigService
import org.noear.solon.annotation.Component
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.Filter
import org.noear.solon.core.handle.FilterChain

@Component(index = 11)
class UgosGatewayAuthFilter(
    private val runtime: AppRuntimeConfig,
    private val config: SystemConfigService,
) : Filter, EventListener<AppLoadEndEvent> {
    override fun onEvent(event: AppLoadEndEvent) {
        if (runtime.isUgos) config.ensureInitializedForGateway()
    }

    override fun doFilter(ctx: Context, chain: FilterChain) {
        if (!runtime.isUgos) return chain.doFilter(ctx)
        if (!isAdminApiRequest(ctx)) {
            ctx.status(403)
            ctx.contentType("application/json;charset=UTF-8")
            ctx.output("""{"code":403,"message":"请从绿联云使用管理员账号打开应用"}""")
            return
        }
        if (!StpUtil.isLogin()) StpUtil.login(SystemConfigService.CONFIG_ID)
        chain.doFilter(ctx)
    }
}

// 绿联本机网关负责验证桌面登录并写入用户身份头。
internal fun isAdminApiRequest(ctx: Context): Boolean {
    val path = ctx.pathNew()
    return ctx.remoteIp() == "127.0.0.1" && ctx.header("Ugreen-User-Type") == "admin" &&
        !ctx.header("Ugreen-User-ID").isNullOrBlank() && path.startsWith("/api/") &&
        !GatewayAuthPolicy.isDisabledLocalAuthEndpoint(ctx.method(), path)
}
