package com.coooolfan.xiaomialbumsyncer.model

import org.babyfish.jimmer.sql.Serialized

@Serialized
data class OidcConfig(
    val displayName: String = DEFAULT_DISPLAY_NAME,
    val issuerUrl: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    val scopes: String = DEFAULT_SCOPES,
    val redirectUri: String = "",
) {
    fun normalizedIssuerUrl(): String = normalizeIssuerUrl(issuerUrl)

    fun isConfigured(): Boolean = normalizedIssuerUrl().isNotEmpty() && clientId.trim().isNotEmpty()

    companion object {
        const val DEFAULT_DISPLAY_NAME = "OIDC"
        const val DEFAULT_SCOPES = "openid profile email"
        const val DISCOVERY_SUFFIX = "/.well-known/openid-configuration"

        fun normalizeIssuerUrl(rawIssuerUrl: String): String =
            rawIssuerUrl.trim().trimEnd('/').removeSuffix(DISCOVERY_SUFFIX).trimEnd('/')
    }
}
