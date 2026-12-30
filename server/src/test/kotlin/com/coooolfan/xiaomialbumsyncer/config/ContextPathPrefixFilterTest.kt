package com.coooolfan.xiaomialbumsyncer.config

import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.noear.solon.core.AppContext
import org.noear.solon.core.Props
import org.noear.solon.core.handle.ContextEmpty
import org.noear.solon.core.handle.FilterChain

class ContextPathPrefixFilterTest {

    private class FakeContext(
        private val rawPath: String,
        private val query: String? = null,
    ) : ContextEmpty() {
        var redirectedUrl: String? = null
        var redirectedCode: Int? = null

        override fun path(): String = rawPath

        override fun queryString(): String? = query

        override fun redirect(url: String, code: Int) {
            redirectedUrl = url
            redirectedCode = code
        }
    }

    @Test
    fun injectsAppRuntimeConfigViaSolonConstructor() {
        val props = Props().apply {
            setProperty("solon.app.platform", "fnos")
            setProperty("solon.app.context-path", "/app/com-coooolfan-xas/")
            setProperty("solon.app.unix-socket", "/tmp/xas.sock")
        }
        val appContext = AppContext(props)
        appContext.beanMake(AppRuntimeConfig::class.java)
        appContext.start()

        val config = appContext.getBean(AppRuntimeConfig::class.java)
        assertEquals(AppPlatform.FNOS, config.platform)
        assertEquals("/app/com-coooolfan-xas", config.normalizedContextPath())
        assertEquals("/tmp/xas.sock", config.unixSocketPath)
        assertTrue(config.isFnos)
        assertTrue(config.isGatewayAuth)
    }

    @Test
    fun normalizesContextPathValues() {
        assertNull(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = null).normalizedContextPath())
        assertNull(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "").normalizedContextPath())
        assertNull(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "   ").normalizedContextPath())
        assertNull(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "/").normalizedContextPath())
        assertNull(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "///").normalizedContextPath())
        assertEquals("/xas", AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "xas").normalizedContextPath())
        assertEquals("/xas", AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "/xas/").normalizedContextPath())
        assertEquals(
            "/app/com-coooolfan-xas",
            AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "/app/com-coooolfan-xas/").normalizedContextPath(),
        )
    }

    @Test
    fun passesThroughWhenContextPathUnset() {
        val filter = ContextPathPrefixFilter(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = ""))
        val ctx = FakeContext("/api/auth/methods")
        var chainCalled = false

        filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertTrue(chainCalled)
        assertEquals("/api/auth/methods", ctx.pathNew())
        assertNull(ctx.redirectedUrl)
    }

    @Test
    fun redirectsExactPrefixWithoutTrailingSlash() {
        val filter = ContextPathPrefixFilter(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "/app/com-coooolfan-xas/"))
        val ctx = FakeContext("/app/com-coooolfan-xas", "foo=bar")
        var chainCalled = false

        filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertFalse(chainCalled)
        assertEquals(302, ctx.redirectedCode)
        assertEquals("/app/com-coooolfan-xas/?foo=bar", ctx.redirectedUrl)
    }

    @Test
    fun stripsPrefixForRootAndSubpaths() {
        val filter = ContextPathPrefixFilter(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "/app/com-coooolfan-xas"))

        val rootCtx = FakeContext("/app/com-coooolfan-xas/")
        var rootCalled = false
        filter.doFilter(rootCtx, FilterChain { rootCalled = true })
        assertTrue(rootCalled)
        assertEquals("/", rootCtx.pathNew())

        val apiCtx = FakeContext("/app/com-coooolfan-xas/api/auth/methods")
        var apiCalled = false
        filter.doFilter(apiCtx, FilterChain { apiCalled = true })
        assertTrue(apiCalled)
        assertEquals("/api/auth/methods", apiCtx.pathNew())
    }

    @Test
    fun doesNotStripUnrelatedPrefixMatch() {
        val filter = ContextPathPrefixFilter(AppRuntimeConfig(AppPlatform.STANDALONE, contextPath = "/xas"))
        val ctx = FakeContext("/xas-other/api/test")
        var chainCalled = false

        filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertTrue(chainCalled)
        assertEquals("/xas-other/api/test", ctx.pathNew())
    }
}
