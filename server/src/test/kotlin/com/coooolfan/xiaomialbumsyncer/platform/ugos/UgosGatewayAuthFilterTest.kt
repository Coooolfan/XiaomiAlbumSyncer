package com.coooolfan.xiaomialbumsyncer.platform.ugos

import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.noear.solon.core.handle.ContextEmpty

class UgosGatewayAuthFilterTest {
    private fun allowed(
        rawPath: String = "/api/auth/methods",
        httpMethod: String = "GET",
        ip: String = "127.0.0.1",
        type: String? = "admin",
        id: String? = "1",
    ) = isAdminApiRequest(object : ContextEmpty() {
        override fun path() = rawPath
        override fun method() = httpMethod
        override fun remoteIp() = ip
        override fun header(name: String): String? = when (name) {
            "Ugreen-User-Type" -> type
            "Ugreen-User-ID" -> id
            else -> null
        }
    })

    @Test
    fun requiresLoopbackAndBothAdminHeaders() {
        assertTrue(AppPlatform.UGOS.isGatewayAuth)
        assertTrue(AppPlatform.FNOS.isGatewayAuth)
        assertFalse(AppPlatform.STANDALONE.isGatewayAuth)
        assertTrue(allowed())
        assertTrue(allowed("/api/ugos/shared-folders"))
        assertFalse(allowed(ip = "192.0.2.1"))
        assertFalse(allowed(type = "user"))
        assertFalse(allowed(type = null))
        assertFalse(allowed(id = null))
        assertFalse(allowed(id = " "))
    }

    @Test
    fun onlyAllowsApplicationApisAndRejectsLocalAuth() {
        assertTrue(allowed("/api/system-config"))
        assertFalse(allowed("/api/system-config", "POST"))
        for (path in listOf("/", "/index.html", "/api/token", "/api/oidc/callback", "/api/passkey/available",
            "/api/system-config/password", "/api/auth/settings/")) {
            assertFalse(allowed(path), path)
        }
    }
}
