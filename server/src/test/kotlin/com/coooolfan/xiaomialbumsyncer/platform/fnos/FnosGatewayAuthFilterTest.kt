package com.coooolfan.xiaomialbumsyncer.platform.fnos

import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.config.UnixSocketBridge
import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import com.coooolfan.xiaomialbumsyncer.platform.GatewayAuthPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.noear.solon.core.handle.ContextEmpty
import org.noear.solon.core.handle.FilterChain
import java.util.concurrent.atomic.AtomicInteger

class FnosGatewayAuthFilterTest {

    private class FakeGatewayContext(
        private val rawPath: String,
        private val httpMethod: String = "GET",
        private val ip: String = "127.0.0.1",
        private val port: Int = 45000,
        private val headers: Map<String, String> = emptyMap(),
    ) : ContextEmpty() {
        private var statusCode: Int = 200

        override fun path(): String = rawPath

        override fun method(): String = httpMethod

        override fun remoteIp(): String = ip

        override fun remotePort(): Int = port

        override fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        override fun status(): Int = statusCode

        override fun statusDoSet(status: Int) {
            statusCode = status
        }

        override fun returnValue(obj: Any?) {
            result = obj
        }
    }

    private data class TestHarness(
        val filter: FnosGatewayAuthFilter,
        val bridge: UnixSocketBridge,
        val initCount: AtomicInteger,
        val loginCount: AtomicInteger,
    )

    private fun newHarness(platform: AppPlatform): TestHarness {
        val runtimeConfig = AppRuntimeConfig(platform)
        val bridge = UnixSocketBridge(runtimeConfig)
        val initCount = AtomicInteger(0)
        val loginCount = AtomicInteger(0)
        val filter = FnosGatewayAuthFilter.forTest(
            runtimeConfig = runtimeConfig,
            unixSocketBridge = bridge,
            ensureInitializedAction = { initCount.incrementAndGet() },
            ensureLoggedInAction = { loginCount.incrementAndGet() },
        )
        return TestHarness(filter, bridge, initCount, loginCount)
    }

    @Test
    fun standaloneModeBypassesGatewayAuthCompletely() {
        val h = newHarness(AppPlatform.STANDALONE)
        val ctx = FakeGatewayContext(rawPath = "/api/token", httpMethod = "GET", ip = "10.0.0.2", port = 12345)
        var chainCalled = false

        h.filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertTrue(chainCalled)
        assertEquals(200, ctx.status())
        assertEquals(0, h.initCount.get())
        assertEquals(0, h.loginCount.get())
    }

    @Test
    fun fnosModeRejectsDirectTcpRequestEvenWithAdminHeader() {
        val h = newHarness(AppPlatform.FNOS)
        val ctx = FakeGatewayContext(
            rawPath = "/api/auth/methods",
            ip = "127.0.0.1",
            port = 45000,
            headers = mapOf("X-Trim-Isadmin" to "true"),
        )
        var chainCalled = false

        h.filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertFalse(chainCalled)
        assertEquals(403, ctx.status())
    }

    @Test
    fun fnosModeRejectsNonAdminRequestFromUnixSocket() {
        val h = newHarness(AppPlatform.FNOS)
        h.bridge.registerAllowedSourcePort(45001)
        val ctx = FakeGatewayContext(
            rawPath = "/api/auth/methods",
            ip = "127.0.0.1",
            port = 45001,
            headers = mapOf("X-Trim-Isadmin" to "false", "X-Trim-Userid" to "1001"),
        )
        var chainCalled = false

        h.filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertFalse(chainCalled)
        assertEquals(403, ctx.status())
    }

    @Test
    fun fnosModeRejectsMissingAdminHeaderFromUnixSocket() {
        val h = newHarness(AppPlatform.FNOS)
        h.bridge.registerAllowedSourcePort(45002)
        val ctx = FakeGatewayContext(
            rawPath = "/",
            ip = "127.0.0.1",
            port = 45002,
            headers = emptyMap(),
        )
        var chainCalled = false

        h.filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertFalse(chainCalled)
        assertEquals(403, ctx.status())
    }

    @Test
    fun fnosModeRejectsDisabledLocalAuthEndpointsWith403() {
        val h = newHarness(AppPlatform.FNOS)
        h.bridge.registerAllowedSourcePort(45003)

        val disabledEndpoints = listOf(
            "POST" to "/api/system-config",
            "POST" to "/api/system-config/password",
            "GET" to "/api/token",
            "DELETE" to "/api/token",
            "GET" to "/api/auth/settings",
            "POST" to "/api/auth/settings",
            "POST" to "/api/passkey/authenticate/start",
            "GET" to "/api/passkey/available",
            "GET" to "/api/oidc/callback",
            "POST" to "/api/oidc/login/start",
        )

        for ((method, path) in disabledEndpoints) {
            val ctx = FakeGatewayContext(
                rawPath = path,
                httpMethod = method,
                ip = "127.0.0.1",
                port = 45003,
                headers = mapOf("X-Trim-Isadmin" to "TRUE"),
            )
            var chainCalled = false
            h.filter.doFilter(ctx, FilterChain { chainCalled = true })
            assertFalse(chainCalled, "Expected $method $path to be rejected")
            assertEquals(403, ctx.status(), "Expected 403 for $method $path")
        }
    }

    @Test
    fun fnosModeAllowsAdminUnixSocketRequestsAndInitializesOnce() {
        val h = newHarness(AppPlatform.FNOS)
        h.bridge.registerAllowedSourcePort(45004)

        val apiCtx = FakeGatewayContext(
            rawPath = "/api/system-config/info",
            httpMethod = "GET",
            ip = "127.0.0.1",
            port = 45004,
            headers = mapOf("X-Trim-Isadmin" to "TRUE"),
        )
        var apiCalled = false
        h.filter.doFilter(apiCtx, FilterChain { apiCalled = true })

        assertTrue(apiCalled)
        assertEquals(200, apiCtx.status())
        assertEquals(1, h.initCount.get())
        assertEquals(1, h.loginCount.get())

        val staticCtx = FakeGatewayContext(
            rawPath = "/index.html",
            httpMethod = "GET",
            ip = "127.0.0.1",
            port = 45004,
            headers = mapOf("X-Trim-Isadmin" to "true"),
        )
        var staticCalled = false
        h.filter.doFilter(staticCtx, FilterChain { staticCalled = true })

        assertTrue(staticCalled)
        assertEquals(1, h.initCount.get())
        assertEquals(1, h.loginCount.get())
    }

    @Test
    fun allowsNonLocalAuthEndpointsClassification() {
        assertFalse(GatewayAuthPolicy.isDisabledLocalAuthEndpoint("GET", "/api/auth/methods"))
        assertFalse(GatewayAuthPolicy.isDisabledLocalAuthEndpoint("GET", "/api/system-config"))
        assertFalse(GatewayAuthPolicy.isDisabledLocalAuthEndpoint("GET", "/api/system-config/info"))
        assertFalse(GatewayAuthPolicy.isDisabledLocalAuthEndpoint("GET", "/api/fnos/shared-folders"))
        assertFalse(GatewayAuthPolicy.isDisabledLocalAuthEndpoint("POST", "/api/fnos/convert-paths"))
        assertFalse(GatewayAuthPolicy.isDisabledLocalAuthEndpoint("GET", "/api/mcp-token"))
        assertFalse(GatewayAuthPolicy.isDisabledLocalAuthEndpoint("GET", "/index.html"))
    }
}
