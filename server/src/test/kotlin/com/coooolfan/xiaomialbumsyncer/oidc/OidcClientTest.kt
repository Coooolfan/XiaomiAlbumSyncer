package com.coooolfan.xiaomialbumsyncer.oidc

import com.coooolfan.xiaomialbumsyncer.model.OidcConfig
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.EdECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

class OidcClientTest {

    private val objectMapper = jacksonObjectMapper()

    @Test
    fun verifiesRs256Es256AndEdDsaIdTokensAndUserInfo() {
        val rsaKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val ecKeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val edKeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

        val jwksKeys = AtomicReference(
            listOf(
                rsaJwk("rsa-1", rsaKeyPair.public as RSAPublicKey),
                ecJwk("ec-1", ecKeyPair.public as ECPublicKey),
                edJwk("ed-1", edKeyPair.public as EdECPublicKey),
            )
        )

        withLocalServer(
            jwksSupplier = { jwksKeys.get() },
            userInfoBody = """{"sub":"user-ed","email":"ed@example.com","preferred_username":"edward","name":"Edward"}""",
        ) { issuerUrl ->
            val client = OidcClient(objectMapper)
            val discovery = client.fetchDiscovery(issuerUrl)
            val config = OidcConfig(
                displayName = "Test IdP",
                issuerUrl = issuerUrl,
                clientId = "xas-client",
                clientSecret = "xas-secret",
            )

            // 1. 授权 URL + PKCE
            val authUrl = client.buildAuthorizationUrl(
                discovery = discovery,
                config = config,
                redirectUri = "http://localhost:8080/api/oidc/callback",
                state = "state-123",
                nonce = "nonce-123",
                codeVerifier = "verifier-123",
            )
            val queryParams = parseQuery(URI.create(authUrl).rawQuery)
            assertEquals("code", queryParams["response_type"])
            assertEquals("xas-client", queryParams["client_id"])
            assertEquals("S256", queryParams["code_challenge_method"])
            assertEquals(OidcClient.computeCodeChallengeS256("verifier-123"), queryParams["code_challenge"])
            assertEquals("openid profile email", queryParams["scope"])

            // 2. RS256 验签
            val rsToken = signJwt(
                header = mapOf("alg" to "RS256", "kid" to "rsa-1", "typ" to "JWT"),
                payload = baseClaims(discovery.issuer, "xas-client", "nonce-123", "user-rsa") + mapOf(
                    "email" to "rsa@example.com",
                    "preferred_username" to "rsa-user",
                    "name" to "RSA Admin",
                ),
                keyPair = rsaKeyPair,
                alg = "RS256",
            )
            val rsaIdentity = client.verifyIdToken(discovery, config, rsToken, "nonce-123")
            assertEquals("user-rsa", rsaIdentity.subject)
            assertEquals("rsa@example.com", rsaIdentity.email)
            assertEquals("RSA Admin", rsaIdentity.name)

            // 3. ES256 验签
            val esToken = signJwt(
                header = mapOf("alg" to "ES256", "kid" to "ec-1", "typ" to "JWT"),
                payload = baseClaims(discovery.issuer, "xas-client", "nonce-ec", "user-ec") + mapOf(
                    "email" to "ec@example.com",
                ),
                keyPair = ecKeyPair,
                alg = "ES256",
            )
            val ecIdentity = client.verifyIdToken(discovery, config, esToken, "nonce-ec")
            assertEquals("user-ec", ecIdentity.subject)
            assertEquals("ec@example.com", ecIdentity.email)

            // 4. EdDSA 验签 + UserInfo 补充
            val edToken = signJwt(
                header = mapOf("alg" to "EdDSA", "kid" to "ed-1", "typ" to "JWT"),
                payload = baseClaims(discovery.issuer, "xas-client", "nonce-ed", "user-ed"),
                keyPair = edKeyPair,
                alg = "EdDSA",
            )
            val edIdentity = client.verifyIdToken(discovery, config, edToken, "nonce-ed", accessToken = "access-1")
            assertEquals("user-ed", edIdentity.subject)
            assertEquals("ed@example.com", edIdentity.email)
            assertEquals("edward", edIdentity.username)
            assertEquals("Edward", edIdentity.name)

            // 5. JWKS 密钥轮换自动刷新
            val rotatedRsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            jwksKeys.set(listOf(rsaJwk("rsa-2", rotatedRsa.public as RSAPublicKey)))
            val rotatedToken = signJwt(
                header = mapOf("alg" to "RS256", "kid" to "rsa-2", "typ" to "JWT"),
                payload = baseClaims(discovery.issuer, "xas-client", "nonce-rot", "user-rot"),
                keyPair = rotatedRsa,
                alg = "RS256",
            )
            assertEquals("user-rot", client.verifyIdToken(discovery, config, rotatedToken, "nonce-rot").subject)
        }
    }

    @Test
    fun rejectsTamperedExpiredWrongNonceWrongAudAndNoneAlgTokens() {
        val rsaKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        withLocalServer(
            jwksSupplier = { listOf(rsaJwk("rsa-1", rsaKeyPair.public as RSAPublicKey)) },
        ) { issuerUrl ->
            val client = OidcClient(objectMapper)
            val discovery = client.fetchDiscovery(issuerUrl)
            val config = OidcConfig(issuerUrl = issuerUrl, clientId = "xas-client")

            // alg=none 必须拒绝
            val noneToken = unsignedJwt(
                mapOf("alg" to "none"),
                baseClaims(discovery.issuer, "xas-client", "n1", "sub-1"),
            )
            assertThrows(IllegalStateException::class.java) {
                client.verifyIdToken(discovery, config, noneToken, "n1")
            }

            // 篡改 payload 签名失效
            val validToken = signJwt(
                header = mapOf("alg" to "RS256", "kid" to "rsa-1"),
                payload = baseClaims(discovery.issuer, "xas-client", "n1", "sub-1"),
                keyPair = rsaKeyPair,
                alg = "RS256",
            )
            val parts = validToken.split('.')
            val forgedPayload = encodeBase64Url(
                objectMapper.writeValueAsBytes(baseClaims(discovery.issuer, "xas-client", "n1", "admin-forged"))
            )
            assertThrows(IllegalStateException::class.java) {
                client.verifyIdToken(discovery, config, "${parts[0]}.$forgedPayload.${parts[2]}", "n1")
            }

            // nonce 不匹配
            assertThrows(IllegalStateException::class.java) {
                client.verifyIdToken(discovery, config, validToken, "wrong-nonce")
            }

            // 已过期
            val expiredToken = signJwt(
                header = mapOf("alg" to "RS256", "kid" to "rsa-1"),
                payload = baseClaims(
                    discovery.issuer,
                    "xas-client",
                    "n1",
                    "sub-1",
                    exp = Instant.now().epochSecond - 300,
                ),
                keyPair = rsaKeyPair,
                alg = "RS256",
            )
            assertThrows(IllegalStateException::class.java) {
                client.verifyIdToken(discovery, config, expiredToken, "n1")
            }

            // aud 不匹配
            val wrongAud = signJwt(
                header = mapOf("alg" to "RS256", "kid" to "rsa-1"),
                payload = baseClaims(discovery.issuer, "other-client", "n1", "sub-1"),
                keyPair = rsaKeyPair,
                alg = "RS256",
            )
            assertThrows(IllegalStateException::class.java) {
                client.verifyIdToken(discovery, config, wrongAud, "n1")
            }

            // 多 aud 但缺少匹配 azp
            val multiAudNoAzp = signJwt(
                header = mapOf("alg" to "RS256", "kid" to "rsa-1"),
                payload = mapOf(
                    "iss" to discovery.issuer,
                    "aud" to listOf("xas-client", "another-client"),
                    "exp" to Instant.now().epochSecond + 300,
                    "nonce" to "n1",
                    "sub" to "sub-1",
                ),
                keyPair = rsaKeyPair,
                alg = "RS256",
            )
            assertThrows(IllegalStateException::class.java) {
                client.verifyIdToken(discovery, config, multiAudNoAzp, "n1")
            }
        }
    }

    @Test
    fun supportsBasicPostAndPublicClientTokenExchange() {
        val rsaKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val lastAuthHeader = AtomicReference<String?>(null)
        val lastBody = AtomicReference<String>("")

        withLocalServer(
            jwksSupplier = { listOf(rsaJwk("rsa-1", rsaKeyPair.public as RSAPublicKey)) },
            authMethods = listOf("client_secret_basic", "client_secret_post"),
            onTokenRequest = { authHeader, body ->
                lastAuthHeader.set(authHeader)
                lastBody.set(body)
                """{"id_token":"dummy-id","access_token":"dummy-access"}"""
            },
        ) { issuerUrl ->
            val client = OidcClient(objectMapper)
            val discovery = client.fetchDiscovery(issuerUrl)

            // 1. 有 clientSecret 且支持 basic -> 走 Basic Auth
            val resp1 = client.exchangeCode(
                discovery = discovery,
                config = OidcConfig(issuerUrl = issuerUrl, clientId = "cid", clientSecret = "csec"),
                code = "code-1",
                redirectUri = "http://localhost:8080/api/oidc/callback",
                codeVerifier = "ver-1",
            )
            assertEquals("dummy-id", resp1.idToken)
            assertTrue(lastAuthHeader.get()?.startsWith("Basic ") == true)

            // 2. Public Client（无 clientSecret）-> 走表单 client_id + code_verifier
            lastAuthHeader.set(null)
            client.exchangeCode(
                discovery = discovery,
                config = OidcConfig(issuerUrl = issuerUrl, clientId = "cid", clientSecret = ""),
                code = "code-2",
                redirectUri = "http://localhost:8080/api/oidc/callback",
                codeVerifier = "ver-2",
            )
            assertEquals(null, lastAuthHeader.get())
            val formParams = parseQuery(lastBody.get())
            assertEquals("cid", formParams["client_id"])
            assertEquals("ver-2", formParams["code_verifier"])
        }
    }

    private fun withLocalServer(
        jwksSupplier: () -> List<Map<String, Any>>,
        authMethods: List<String> = listOf("client_secret_basic"),
        userInfoBody: String = """{"sub":"none"}""",
        onTokenRequest: (authHeader: String?, body: String) -> String = { _, _ -> "{}" },
        block: (issuerUrl: String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}/oidc"
        server.createContext("/oidc/.well-known/openid-configuration") { ex ->
            val body = objectMapper.writeValueAsBytes(
                mapOf(
                    "issuer" to baseUrl,
                    "authorization_endpoint" to "$baseUrl/authorize",
                    "token_endpoint" to "$baseUrl/token",
                    "jwks_uri" to "$baseUrl/jwks",
                    "userinfo_endpoint" to "$baseUrl/userinfo",
                    "token_endpoint_auth_methods_supported" to authMethods,
                )
            )
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/oidc/jwks") { ex ->
            val body = objectMapper.writeValueAsBytes(mapOf("keys" to jwksSupplier()))
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/oidc/token") { ex ->
            val reqBody = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val resp = onTokenRequest(ex.requestHeaders.getFirst("Authorization"), reqBody)
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/oidc/userinfo") { ex ->
            val resp = userInfoBody.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            block(baseUrl)
        } finally {
            server.stop(0)
        }
    }

    private fun baseClaims(
        issuer: String,
        clientId: String,
        nonce: String,
        sub: String,
        exp: Long = Instant.now().epochSecond + 300,
    ): Map<String, Any> = mapOf(
        "iss" to issuer,
        "aud" to clientId,
        "exp" to exp,
        "iat" to Instant.now().epochSecond,
        "nonce" to nonce,
        "sub" to sub,
    )

    private fun signJwt(header: Map<String, Any>, payload: Map<String, Any>, keyPair: KeyPair, alg: String): String {
        val encodedHeader = encodeBase64Url(objectMapper.writeValueAsBytes(header))
        val encodedPayload = encodeBase64Url(objectMapper.writeValueAsBytes(payload))
        val signingInput = "$encodedHeader.$encodedPayload".toByteArray(StandardCharsets.US_ASCII)
        val sig = when (alg) {
            "RS256" -> Signature.getInstance("SHA256withRSA")
            "ES256" -> Signature.getInstance("SHA256withECDSAinP1363Format")
            "EdDSA" -> Signature.getInstance("EdDSA")
            else -> error("unsupported alg: $alg")
        }
        sig.initSign(keyPair.private)
        sig.update(signingInput)
        val encodedSig = encodeBase64Url(sig.sign())
        return "$encodedHeader.$encodedPayload.$encodedSig"
    }

    private fun unsignedJwt(header: Map<String, Any>, payload: Map<String, Any>): String {
        val encodedHeader = encodeBase64Url(objectMapper.writeValueAsBytes(header))
        val encodedPayload = encodeBase64Url(objectMapper.writeValueAsBytes(payload))
        return "$encodedHeader.$encodedPayload."
    }

    private fun rsaJwk(kid: String, key: RSAPublicKey): Map<String, Any> = mapOf(
        "kty" to "RSA",
        "kid" to kid,
        "use" to "sig",
        "alg" to "RS256",
        "n" to encodeBase64Url(unsignedBytes(key.modulus)),
        "e" to encodeBase64Url(unsignedBytes(key.publicExponent)),
    )

    private fun ecJwk(kid: String, key: ECPublicKey): Map<String, Any> = mapOf(
        "kty" to "EC",
        "crv" to "P-256",
        "kid" to kid,
        "use" to "sig",
        "alg" to "ES256",
        "x" to encodeBase64Url(fixedLengthUnsignedBytes(key.w.affineX, 32)),
        "y" to encodeBase64Url(fixedLengthUnsignedBytes(key.w.affineY, 32)),
    )

    private fun edJwk(kid: String, key: EdECPublicKey): Map<String, Any> {
        val point = key.point
        val raw = fixedLengthUnsignedBytes(point.y, 32)
        raw.reverse()
        if (point.isXOdd) {
            raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() or 0x80).toByte()
        }
        return mapOf(
            "kty" to "OKP",
            "crv" to "Ed25519",
            "kid" to kid,
            "use" to "sig",
            "alg" to "EdDSA",
            "x" to encodeBase64Url(raw),
        )
    }

    private fun unsignedBytes(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }

    private fun fixedLengthUnsignedBytes(value: BigInteger, length: Int): ByteArray {
        val raw = unsignedBytes(value)
        if (raw.size == length) return raw
        val padded = ByteArray(length)
        System.arraycopy(raw, 0, padded, length - raw.size, raw.size)
        return padded
    }

    private fun encodeBase64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun parseQuery(query: String): Map<String, String> =
        query.split('&').filter { it.isNotBlank() }.associate { pair ->
            val idx = pair.indexOf('=')
            val key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8)
            val value = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8)
            key to value
        }
}
