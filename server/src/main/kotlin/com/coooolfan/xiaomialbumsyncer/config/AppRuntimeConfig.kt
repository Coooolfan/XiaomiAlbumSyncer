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

    val platform: AppPlatform
        get() = AppPlatform.fromWireValue(configuredPlatform)

    val contextPath: String?
        get() = normalizeContextPath(configuredContextPath)

    val unixSocketPath: String?
        get() = configuredUnixSocketPath.trim().takeIf { it.isNotEmpty() }

    val isFnos: Boolean
        get() = platform == AppPlatform.FNOS

    val isGatewayAuth: Boolean
        get() = platform.isGatewayAuth

    @Init
    fun logRuntimeConfig() {
        log.info(
            "运行环境配置: platform={}, contextPath={}, unixSocket={}",
            platform.wireValue,
            contextPath ?: "/",
            unixSocketPath ?: "(disabled)",
        )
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
            }
        }

        fun normalizeContextPath(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val withoutTrailing = trimmed.trimEnd('/')
            if (withoutTrailing.isEmpty()) return null
            val withoutLeading = withoutTrailing.trimStart('/')
            if (withoutLeading.isEmpty()) return null
            return "/$withoutLeading"
        }
    }
}
