package com.coooolfan.xiaomialbumsyncer.config

import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.Filter
import org.noear.solon.core.handle.FilterChain

@Component(index = -200)
class ContextPathPrefixFilter(
    private val runtimeConfig: AppRuntimeConfig,
) : Filter {

    override fun doFilter(ctx: Context, chain: FilterChain) {
        val prefix = runtimeConfig.contextPath
        if (prefix == null) {
            chain.doFilter(ctx)
            return
        }

        val path = ctx.pathNew()
        if (path == prefix) {
            val query = ctx.queryString()
            val target = if (query.isNullOrEmpty()) "$prefix/" else "$prefix/?$query"
            ctx.redirect(target, 302)
            return
        }

        val prefixWithSlash = "$prefix/"
        if (path.startsWith(prefixWithSlash)) {
            val stripped = path.substring(prefix.length)
            ctx.pathNew(stripped.ifEmpty { "/" })
        }

        chain.doFilter(ctx)
    }
}
