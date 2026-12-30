package com.coooolfan.xiaomialbumsyncer.config

import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.Filter
import org.noear.solon.core.handle.FilterChain

/**
 * 子路径前缀剥离与尾斜杠重定向过滤器（对应 `solon.app.context-path` / `SERVER_CONTEXT_PATH`）。
 *
 * Solon 内置的 `ContextPathFilter` 命中无尾斜杠前缀时仅内部改写路径而不发 302 重定向，
 * 会导致前端相对资源（`base: './'`）按父目录解析而 404，以及限定在 `${prefix}/` 的 Cookie 不生效。
 */
@Component(index = -200)
class ContextPathPrefixFilter(
    runtimeConfig: AppRuntimeConfig,
) : Filter {

    private val prefix: String? = runtimeConfig.normalizedContextPath()

    override fun doFilter(ctx: Context, chain: FilterChain) {
        val prefix = prefix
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
