package com.coooolfan.xiaomialbumsyncer.platform

internal object GatewayAuthPolicy {
    private val DISABLED_PREFIXES = listOf("/api/token", "/api/passkey", "/api/oidc")
    private val DISABLED_EXACT_PATHS = setOf("/api/system-config/password", "/api/auth/settings")

    fun isDisabledLocalAuthEndpoint(method: String, path: String): Boolean {
        val normalizedPath = path.trimEnd('/').ifEmpty { "/" }
        return DISABLED_PREFIXES.any { normalizedPath == it || normalizedPath.startsWith("$it/") } ||
            normalizedPath in DISABLED_EXACT_PATHS ||
            (normalizedPath == "/api/system-config" && method.equals("POST", ignoreCase = true))
    }
}
