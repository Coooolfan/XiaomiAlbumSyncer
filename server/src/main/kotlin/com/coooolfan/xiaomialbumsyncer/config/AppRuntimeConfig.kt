package com.coooolfan.xiaomialbumsyncer.config

import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import org.noear.solon.annotation.Init
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory

@Managed
class AppRuntimeConfig(
    @param:Inject(value = $$"${solon.app.platform:standalone}")
    val platform: AppPlatform,
    @param:Inject(value = $$"${solon.app.context-path:}", required = false)
    val contextPath: String? = null,
    @param:Inject(value = $$"${solon.app.unix-socket:}", required = false)
    val unixSocketPath: String? = null,
) {
    val isFnos: Boolean
        get() = platform == AppPlatform.FNOS

    val isUgos: Boolean
        get() = platform == AppPlatform.UGOS

    val isGatewayAuth: Boolean
        get() = platform.isGatewayAuth

    fun normalizedContextPath(): String? =
        contextPath?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "/$it" }

    @Init
    fun logRuntimeConfig() {
        log.info(
            "运行环境配置: platform={}, contextPath={}, unixSocket={}",
            platform.wireValue,
            normalizedContextPath() ?: "/",
            unixSocketPath?.trim()?.takeIf { it.isNotEmpty() } ?: "(disabled)",
        )
    }

    companion object {
        private val log = LoggerFactory.getLogger(AppRuntimeConfig::class.java)
    }
}
