package com.coooolfan.xiaomialbumsyncer.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
    fun normalizesContextPathValues() {
        assertNull(AppRuntimeConfig.normalizeContextPath(null))
        assertNull(AppRuntimeConfig.normalizeContextPath(""))
        assertNull(AppRuntimeConfig.normalizeContextPath("   "))
        assertNull(AppRuntimeConfig.normalizeContextPath("/"))
        assertNull(AppRuntimeConfig.normalizeContextPath("///"))
        assertEquals("/xas", AppRuntimeConfig.normalizeContextPath("xas"))
        assertEquals("/xas", AppRuntimeConfig.normalizeContextPath("/xas/"))
        assertEquals("/app/com-coooolfan-xas", AppRuntimeConfig.normalizeContextPath("/app/com-coooolfan-xas/"))
    }

    @Test
    fun passesThroughWhenContextPathUnset() {
        val filter = ContextPathPrefixFilter(AppRuntimeConfig.forTest(rawContextPath = ""))
        val ctx = FakeContext("/api/auth/methods")
        var chainCalled = false

        filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertTrue(chainCalled)
        assertEquals("/api/auth/methods", ctx.pathNew())
        assertNull(ctx.redirectedUrl)
    }

    @Test
    fun redirectsExactPrefixWithoutTrailingSlash() {
        val filter = ContextPathPrefixFilter(AppRuntimeConfig.forTest(rawContextPath = "/app/com-coooolfan-xas/"))
        val ctx = FakeContext("/app/com-coooolfan-xas", "foo=bar")
        var chainCalled = false

        filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertFalse(chainCalled)
        assertEquals(302, ctx.redirectedCode)
        assertEquals("/app/com-coooolfan-xas/?foo=bar", ctx.redirectedUrl)
    }

    @Test
    fun stripsPrefixForRootAndSubpaths() {
        val filter = ContextPathPrefixFilter(AppRuntimeConfig.forTest(rawContextPath = "/app/com-coooolfan-xas"))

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
        val filter = ContextPathPrefixFilter(AppRuntimeConfig.forTest(rawContextPath = "/xas"))
        val ctx = FakeContext("/xas-other/api/test")
        var chainCalled = false

        filter.doFilter(ctx, FilterChain { chainCalled = true })

        assertTrue(chainCalled)
        assertEquals("/xas-other/api/test", ctx.pathNew())
    }
}
