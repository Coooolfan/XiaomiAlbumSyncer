package com.coooolfan.xiaomialbumsyncer.config

import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import org.noear.solon.annotation.Init
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory

@Managed
class AppRuntimeConfig {

    @Inject(value = $$"${solon.app.platform:standalone}", required = false)
    private var configuredPlatform: String = AppPlatform.STANDALONE.wireValue

    @Inject(value = $$"${solon.app.context-path:}", required = false)
    private var configuredContextPath: String = ""

    @Inject(value = $$"${solon.app.unix-socket:}", required = false)
    private var configuredUnixSocketPath: String = ""

    var platform: AppPlatform = AppPlatform.STANDALONE
        private set

    var contextPath: String? = null
        private set

    var unixSocketPath: String? = null
        private set

    val isFnos: Boolean
        get() = platform == AppPlatform.FNOS

    val isGatewayAuth: Boolean
        get() = platform.isGatewayAuth

    @Init
    fun init() {
        resolve()
        log.info(
            "运行环境配置: platform={}, contextPath={}, unixSocket={}",
            platform.wireValue,
            contextPath ?: "/",
            unixSocketPath ?: "(disabled)",
        )
    }

    private fun resolve() {
        platform = AppPlatform.fromWireValue(configuredPlatform)
        contextPath = normalizeContextPath(configuredContextPath)
        unixSocketPath = configuredUnixSocketPath.trim().takeIf { it.isNotEmpty() }
    }

    companion object {
        private val log = LoggerFactory.getLogger(AppRuntimeConfig::class.java)

        fun forTest(
            rawPlatform: String = AppPlatform.STANDALONE.wireValue,
            rawContextPath: String = "",
            rawUnixSocketPath: String = "",
        ): AppRuntimeConfig {
            return AppRuntimeConfig().apply {
                configuredPlatform = rawPlatform
                configuredContextPath = rawContextPath
                configuredUnixSocketPath = rawUnixSocketPath
                resolve()
            }
        }

        fun normalizeContextPath(raw: String?): String? =
            raw?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "/$it" }
    }
}
