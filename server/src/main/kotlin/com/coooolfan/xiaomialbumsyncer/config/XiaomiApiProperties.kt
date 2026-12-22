package com.coooolfan.xiaomialbumsyncer.config

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed

/**
 * 小米云 API 与实时推送地址配置。
 *
 * 生产环境默认访问 i.mi.com / account.xiaomi.com / app.chat.xiaomi.net:5170，
 * API E2E 测试通过环境变量将请求切换到本地 mock 服务。
 */
@Managed
class XiaomiApiProperties {

    @Inject(value = $$"${xiaomi.api.base-url}")
    private lateinit var configuredBaseUrl: String

    @Inject(value = $$"${xiaomi.api.passport-base-url:https://account.xiaomi.com}")
    private var configuredPassportBaseUrl: String = DEFAULT_PASSPORT_BASE_URL

    @Inject(value = $$"${xiaomi.api.push-host:app.chat.xiaomi.net}")
    var pushHost: String = DEFAULT_PUSH_HOST

    @Inject(value = $$"${xiaomi.api.push-port:5170}")
    var pushPort: Int = DEFAULT_PUSH_PORT

    @Inject(value = $$"${xiaomi.api.push-tls:true}")
    var pushTls: Boolean = true

    @Inject(value = $$"${xiaomi.api.push-debounce-ms:5000}")
    var pushDebounceMs: Long = DEFAULT_PUSH_DEBOUNCE_MS

    val baseUrl: HttpUrl by lazy {
        configuredBaseUrl.trimEnd('/').plus('/').toHttpUrl()
    }

    val passportBaseUrl: HttpUrl by lazy {
        configuredPassportBaseUrl.trimEnd('/').plus('/').toHttpUrl()
    }

    fun url(pathAndQuery: String): String {
        return baseUrl.resolve(pathAndQuery.trimStart('/'))?.toString()
            ?: throw IllegalArgumentException("无法基于 $baseUrl 解析小米 API 地址: $pathAndQuery")
    }

    fun passportUrl(pathAndQuery: String): String {
        return passportBaseUrl.resolve(pathAndQuery.trimStart('/'))?.toString()
            ?: throw IllegalArgumentException("无法基于 $passportBaseUrl 解析小米 Passport 地址: $pathAndQuery")
    }

    /**
     * 生产默认地址（i.mi.com）或显式覆盖了自定义 push-host 时启用 MiPush 长连接；
     * 仅切换了 HTTP mock 地址而未指定 push-host 的测试环境自动跳过外部连接。
     */
    fun isPushEnabled(): Boolean =
        baseUrl.host.equals("i.mi.com", ignoreCase = true) ||
            !pushHost.equals(DEFAULT_PUSH_HOST, ignoreCase = true)

    companion object {
        const val DEFAULT_PASSPORT_BASE_URL = "https://account.xiaomi.com"
        const val DEFAULT_PUSH_HOST = "app.chat.xiaomi.net"
        const val DEFAULT_PUSH_PORT = 5170
        const val DEFAULT_PUSH_DEBOUNCE_MS = 5_000L
    }
}
