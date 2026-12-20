package com.coooolfan.xiaomialbumsyncer.oidc

import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.model.OidcConfig
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.noear.solon.annotation.Managed
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.EdECPoint
import java.security.spec.EdECPublicKeySpec
import java.security.spec.MGF1ParameterSpec
import java.security.spec.NamedParameterSpec
import java.security.spec.PSSParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class OidcDiscoveryDocument(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val jwksUri: String,
    val userinfoEndpoint: String?,
    val tokenEndpointAuthMethodsSupported: List<String>,
)

data class OidcTokenResponse(
    val idToken: String,
    val accessToken: String?,
)

data class OidcVerifiedIdentity(
    val issuer: String,
    val subject: String,
    val name: String?,
    val email: String?,
    val username: String?,
)

@Managed
class OidcClient(
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(OidcClient::class.java)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private data class CacheEntry<T>(
        val value: T,
        val expiresAt: Long,
    )

    private val discoveryCache = ConcurrentHashMap<String, CacheEntry<OidcDiscoveryDocument>>()
    private val jwksCache = ConcurrentHashMap<String, CacheEntry<List<JsonNode>>>()

    fun normalizeIssuerUrl(rawIssuerUrl: String): String {
        val trimmed = rawIssuerUrl.trim().trimEnd('/')
        return trimmed.removeSuffix(DISCOVERY_SUFFIX).trimEnd('/')
    }

    fun fetchDiscovery(issuerUrl: String, forceRefresh: Boolean = false): OidcDiscoveryDocument {
        val normalized = normalizeIssuerUrl(issuerUrl)
        if (normalized.isEmpty()) {
            throw BadRequestException("Issuer URL 不能为空")
        }
        val parsed = normalized.toHttpUrlOrNull()
            ?: throw BadRequestException("Issuer URL 格式无效")
        if (parsed.scheme != "https" && parsed.scheme != "http") {
            throw BadRequestException("Issuer URL 仅支持 http 或 https 协议")
        }

        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = discoveryCache[normalized]
            if (cached != null && cached.expiresAt > now) {
                return cached.value
            }
        }

        val discoveryUrl = "$normalized$DISCOVERY_SUFFIX"
        val request = Request.Builder()
            .url(discoveryUrl)
            .header("Accept", "application/json")
            .get()
            .build()

        val root = executeJsonRequest(request, "获取 OIDC Discovery 文档失败")
        val issuer = root.requiredText("issuer")
        val authorizationEndpoint = root.requiredText("authorization_endpoint")
        val tokenEndpoint = root.requiredText("token_endpoint")
        val jwksUri = root.requiredText("jwks_uri")
        val userinfoEndpoint = root.optionalText("userinfo_endpoint")
        val authMethods = root.path("token_endpoint_auth_methods_supported")
            .takeIf { it.isArray }
            ?.mapNotNull { it.asText(null)?.takeIf(String::isNotBlank) }
            ?: emptyList()

        val doc = OidcDiscoveryDocument(
            issuer = issuer,
            authorizationEndpoint = authorizationEndpoint,
            tokenEndpoint = tokenEndpoint,
            jwksUri = jwksUri,
            userinfoEndpoint = userinfoEndpoint,
            tokenEndpointAuthMethodsSupported = authMethods,
        )
        if (normalizeIssuerUrl(doc.issuer) != normalized) {
            throw IllegalStateException("OIDC Discovery 返回的 issuer (${doc.issuer}) 与配置的 Issuer URL ($normalized) 不一致")
        }
        discoveryCache[normalized] = CacheEntry(doc, now + CACHE_TTL_MS)
        return doc
    }

    fun buildAuthorizationUrl(
        discovery: OidcDiscoveryDocument,
        config: OidcConfig,
        redirectUri: String,
        state: String,
        nonce: String,
        codeVerifier: String,
    ): String {
        val baseUrl = discovery.authorizationEndpoint.toHttpUrlOrNull()
            ?: throw IllegalStateException("OIDC authorization_endpoint 无效")
        val scopes = normalizeScopes(config.scopes)
        val codeChallenge = computeCodeChallengeS256(codeVerifier)

        return baseUrl.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", config.clientId.trim())
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("scope", scopes)
            .addQueryParameter("state", state)
            .addQueryParameter("nonce", nonce)
            .addQueryParameter("code_challenge", codeChallenge)
            .addQueryParameter("code_challenge_method", "S256")
            .build()
            .toString()
    }

    fun exchangeCode(
        discovery: OidcDiscoveryDocument,
        config: OidcConfig,
        code: String,
        redirectUri: String,
        codeVerifier: String,
    ): OidcTokenResponse {
        val clientId = config.clientId.trim()
        val clientSecret = config.clientSecret.trim()
        val useBasicAuth = clientSecret.isNotEmpty() && shouldUseClientSecretBasic(discovery)

        val formBuilder = FormBody.Builder(StandardCharsets.UTF_8)
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("code_verifier", codeVerifier)

        if (!useBasicAuth) {
            formBuilder.add("client_id", clientId)
            if (clientSecret.isNotEmpty()) {
                formBuilder.add("client_secret", clientSecret)
            }
        }

        val requestBuilder = Request.Builder()
            .url(discovery.tokenEndpoint)
            .header("Accept", "application/json")
            .post(formBuilder.build())

        if (useBasicAuth) {
            val encodedId = URLEncoder.encode(clientId, StandardCharsets.UTF_8)
            val encodedSecret = URLEncoder.encode(clientSecret, StandardCharsets.UTF_8)
            val basic = Base64.getEncoder()
                .encodeToString("$encodedId:$encodedSecret".toByteArray(StandardCharsets.UTF_8))
            requestBuilder.header("Authorization", "Basic $basic")
        }

        val root = executeJsonRequest(requestBuilder.build(), "向 OIDC 提供商换取令牌失败")
        val idToken = root.optionalText("id_token")
            ?: throw IllegalStateException("OIDC 令牌响应缺少 id_token")
        val accessToken = root.optionalText("access_token")
        return OidcTokenResponse(idToken = idToken, accessToken = accessToken)
    }

    fun verifyIdToken(
        discovery: OidcDiscoveryDocument,
        config: OidcConfig,
        idToken: String,
        expectedNonce: String,
        accessToken: String? = null,
        now: Instant = Instant.now(),
    ): OidcVerifiedIdentity {
        val parts = idToken.split('.')
        if (parts.size != 3) {
            throw IllegalStateException("ID Token 格式无效")
        }

        val headerJson = objectMapper.readTree(decodeBase64Url(parts[0]))
        val payloadJson = objectMapper.readTree(decodeBase64Url(parts[1]))
        val signatureBytes = decodeBase64Url(parts[2])
        val signingInput = "${parts[0]}.${parts[1]}".toByteArray(StandardCharsets.US_ASCII)

        val alg = headerJson.optionalText("alg")
            ?: throw IllegalStateException("ID Token 缺少签名算法")
        val kid = headerJson.optionalText("kid")
        if (alg !in SUPPORTED_ALGORITHMS) {
            throw IllegalStateException("不支持的 ID Token 签名算法: $alg")
        }

        verifySignature(discovery.jwksUri, alg, kid, signingInput, signatureBytes)

        val tokenIssuer = payloadJson.optionalText("iss")
            ?: throw IllegalStateException("ID Token 缺少 iss 声明")
        if (tokenIssuer != discovery.issuer) {
            throw IllegalStateException("ID Token 的 iss 与提供商不匹配")
        }

        val clientId = config.clientId.trim()
        verifyAudience(payloadJson, clientId)

        val nowEpoch = now.epochSecond
        val exp = payloadJson.path("exp").takeIf { it.isNumber }?.asLong()
            ?: throw IllegalStateException("ID Token 缺少 exp 声明")
        if (nowEpoch - CLOCK_SKEW_SECONDS > exp) {
            throw IllegalStateException("ID Token 已过期")
        }

        val nbf = payloadJson.path("nbf").takeIf { it.isNumber }?.asLong()
        if (nbf != null && nowEpoch + CLOCK_SKEW_SECONDS < nbf) {
            throw IllegalStateException("ID Token 尚未生效")
        }

        val nonce = payloadJson.optionalText("nonce")
        if (nonce != expectedNonce) {
            throw IllegalStateException("ID Token 的 nonce 校验失败")
        }

        val subject = payloadJson.optionalText("sub")
            ?: throw IllegalStateException("ID Token 缺少 sub 声明")

        var name = payloadJson.optionalText("name")
        var email = payloadJson.optionalText("email")
        var username = payloadJson.optionalText("preferred_username")

        if (name == null && email == null && username == null &&
            !accessToken.isNullOrBlank() && !discovery.userinfoEndpoint.isNullOrBlank()
        ) {
            fetchUserInfo(discovery.userinfoEndpoint, accessToken, subject)?.let { info ->
                name = info.optionalText("name")
                email = info.optionalText("email")
                username = info.optionalText("preferred_username")
            }
        }

        return OidcVerifiedIdentity(
            issuer = normalizeIssuerUrl(discovery.issuer),
            subject = subject,
            name = name,
            email = email,
            username = username,
        )
    }

    private fun fetchUserInfo(userinfoEndpoint: String, accessToken: String, expectedSub: String): JsonNode? {
        return try {
            val request = Request.Builder()
                .url(userinfoEndpoint)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .get()
                .build()
            val root = executeJsonRequest(request, "获取 OIDC UserInfo 失败")
            val userInfoSub = root.optionalText("sub")
            if (userInfoSub != null && userInfoSub != expectedSub) {
                log.warn("OIDC UserInfo 的 sub 与 ID Token 不一致，已忽略 UserInfo 补充信息")
                null
            } else {
                root
            }
        } catch (e: Exception) {
            log.warn("获取 OIDC UserInfo 失败，继续使用 ID Token 声明: ${e.message}")
            null
        }
    }

    private fun verifyAudience(payload: JsonNode, clientId: String) {
        val audNode = payload.path("aud")
        val audiences = when {
            audNode.isTextual -> listOf(audNode.asText())
            audNode.isArray -> audNode.mapNotNull { it.takeIf(JsonNode::isTextual)?.asText() }
            else -> emptyList()
        }
        if (clientId !in audiences) {
            throw IllegalStateException("ID Token 的 aud 不包含当前 Client ID")
        }
        if (audiences.size > 1) {
            val azp = payload.optionalText("azp")
            if (azp != clientId) {
                throw IllegalStateException("ID Token 包含多个 aud 时 azp 必须匹配当前 Client ID")
            }
        }
    }

    private fun verifySignature(
        jwksUri: String,
        alg: String,
        kid: String?,
        signingInput: ByteArray,
        signatureBytes: ByteArray,
    ) {
        var keys = fetchJwks(jwksUri, forceRefresh = false)
        var candidates = selectCandidateKeys(keys, alg, kid)
        if (candidates.isEmpty()) {
            keys = fetchJwks(jwksUri, forceRefresh = true)
            candidates = selectCandidateKeys(keys, alg, kid)
        }
        if (candidates.isEmpty()) {
            throw IllegalStateException("在 JWKS 中未找到匹配的公钥 (alg=$alg, kid=${kid ?: "<none>"})")
        }

        val verified = candidates.any { jwk ->
            try {
                val publicKey = jwkToPublicKey(jwk, alg)
                verifyWithKey(publicKey, alg, signingInput, signatureBytes)
            } catch (e: Exception) {
                log.debug("候选 JWK 验签失败: ${e.message}")
                false
            }
        }
        if (!verified) {
            throw IllegalStateException("ID Token 签名校验失败")
        }
    }

    private fun fetchJwks(jwksUri: String, forceRefresh: Boolean): List<JsonNode> {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = jwksCache[jwksUri]
            if (cached != null && cached.expiresAt > now) {
                return cached.value
            }
        }

        val request = Request.Builder()
            .url(jwksUri)
            .header("Accept", "application/json")
            .get()
            .build()
        val root = executeJsonRequest(request, "获取 OIDC JWKS 公钥集失败")
        val keysNode = root.path("keys")
        if (!keysNode.isArray) {
            throw IllegalStateException("JWKS 响应缺少 keys 数组")
        }
        val keys = keysNode.toList()
        jwksCache[jwksUri] = CacheEntry(keys, now + CACHE_TTL_MS)
        return keys
    }

    private fun selectCandidateKeys(keys: List<JsonNode>, alg: String, kid: String?): List<JsonNode> {
        val expectedKty = when {
            alg.startsWith("RS") || alg.startsWith("PS") -> "RSA"
            alg.startsWith("ES") -> "EC"
            alg == "EdDSA" -> "OKP"
            else -> return emptyList()
        }
        return keys.filter { key ->
            val keyKty = key.optionalText("kty")
            val keyUse = key.optionalText("use")
            val keyAlg = key.optionalText("alg")
            val keyId = key.optionalText("kid")
            keyKty == expectedKty &&
                (keyUse == null || keyUse == "sig") &&
                (keyAlg == null || keyAlg == alg) &&
                (kid == null || keyId == kid)
        }
    }

    private fun jwkToPublicKey(jwk: JsonNode, alg: String): PublicKey {
        return when (val kty = jwk.requiredText("kty")) {
            "RSA" -> {
                val n = BigInteger(1, decodeBase64Url(jwk.requiredText("n")))
                val e = BigInteger(1, decodeBase64Url(jwk.requiredText("e")))
                KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e))
            }

            "EC" -> {
                val crv = jwk.requiredText("crv")
                val expectedCrv = when (alg) {
                    "ES256" -> "P-256"
                    "ES384" -> "P-384"
                    "ES512" -> "P-521"
                    else -> throw IllegalStateException("不支持的 EC 算法: $alg")
                }
                if (crv != expectedCrv) {
                    throw IllegalStateException("JWK 曲线 $crv 与算法 $alg 不匹配")
                }
                val stdName = when (crv) {
                    "P-256" -> "secp256r1"
                    "P-384" -> "secp384r1"
                    "P-521" -> "secp521r1"
                    else -> throw IllegalStateException("不支持的 EC 曲线: $crv")
                }
                val x = BigInteger(1, decodeBase64Url(jwk.requiredText("x")))
                val y = BigInteger(1, decodeBase64Url(jwk.requiredText("y")))
                val params = AlgorithmParameters.getInstance("EC").apply {
                    init(ECGenParameterSpec(stdName))
                }.getParameterSpec(ECParameterSpec::class.java)
                KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
            }

            "OKP" -> {
                val crv = jwk.requiredText("crv")
                if (crv != "Ed25519" && crv != "Ed448") {
                    throw IllegalStateException("不支持的 OKP 曲线: $crv")
                }
                val xBytes = decodeBase64Url(jwk.requiredText("x"))
                if (xBytes.isEmpty()) {
                    throw IllegalStateException("OKP 公钥 x 为空")
                }
                val copy = xBytes.copyOf()
                val lastIdx = copy.lastIndex
                val xOdd = (copy[lastIdx].toInt() and 0x80) != 0
                copy[lastIdx] = (copy[lastIdx].toInt() and 0x7F).toByte()
                copy.reverse()
                val y = BigInteger(1, copy)
                val spec = EdECPublicKeySpec(NamedParameterSpec(crv), EdECPoint(xOdd, y))
                KeyFactory.getInstance(crv).generatePublic(spec)
            }

            else -> throw IllegalStateException("不支持的 JWK 类型: $kty")
        }
    }

    private fun verifyWithKey(
        publicKey: PublicKey,
        alg: String,
        signingInput: ByteArray,
        signatureBytes: ByteArray,
    ): Boolean {
        val signature = when (alg) {
            "RS256" -> Signature.getInstance("SHA256withRSA")
            "RS384" -> Signature.getInstance("SHA384withRSA")
            "RS512" -> Signature.getInstance("SHA512withRSA")
            "PS256" -> Signature.getInstance("RSASSA-PSS").apply {
                setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
            }
            "PS384" -> Signature.getInstance("RSASSA-PSS").apply {
                setParameter(PSSParameterSpec("SHA-384", "MGF1", MGF1ParameterSpec.SHA384, 48, 1))
            }
            "PS512" -> Signature.getInstance("RSASSA-PSS").apply {
                setParameter(PSSParameterSpec("SHA-512", "MGF1", MGF1ParameterSpec.SHA512, 64, 1))
            }
            "ES256" -> Signature.getInstance("SHA256withECDSAinP1363Format")
            "ES384" -> Signature.getInstance("SHA384withECDSAinP1363Format")
            "ES512" -> Signature.getInstance("SHA512withECDSAinP1363Format")
            "EdDSA" -> Signature.getInstance("EdDSA")
            else -> throw IllegalStateException("不支持的签名算法: $alg")
        }
        signature.initVerify(publicKey)
        signature.update(signingInput)
        return signature.verify(signatureBytes)
    }

    private fun shouldUseClientSecretBasic(discovery: OidcDiscoveryDocument): Boolean {
        val methods = discovery.tokenEndpointAuthMethodsSupported
        if (methods.isEmpty()) return true
        if ("client_secret_basic" in methods) return true
        return "client_secret_post" !in methods
    }

    private fun executeJsonRequest(request: Request, errorPrefix: String): JsonNode {
        httpClient.newCall(request).execute().use { response ->
            val bodyText = response.body.string()
            if (!response.isSuccessful) {
                val detail = extractOidcError(bodyText) ?: "HTTP ${response.code}"
                throw IllegalStateException("$errorPrefix: $detail")
            }
            return try {
                objectMapper.readTree(bodyText)
            } catch (e: Exception) {
                throw IllegalStateException("$errorPrefix: 响应不是有效 JSON", e)
            }
        }
    }

    private fun extractOidcError(bodyText: String): String? {
        if (bodyText.isBlank()) return null
        return try {
            val node = objectMapper.readTree(bodyText)
            val err = node.optionalText("error")
            val desc = node.optionalText("error_description")
            listOfNotNull(err, desc).joinToString(": ").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            bodyText.take(200)
        }
    }

    private fun JsonNode.requiredText(field: String): String =
        optionalText(field) ?: throw IllegalStateException("OIDC 响应缺少必填字段: $field")

    private fun JsonNode.optionalText(field: String): String? {
        val node = path(field)
        return if (node.isTextual) node.asText().trim().takeIf { it.isNotEmpty() } else null
    }

    companion object {
        private const val DISCOVERY_SUFFIX = "/.well-known/openid-configuration"
        private const val CACHE_TTL_MS = 10 * 60 * 1000L
        private const val CLOCK_SKEW_SECONDS = 60L

        private val SUPPORTED_ALGORITHMS = setOf(
            "RS256", "RS384", "RS512",
            "PS256", "PS384", "PS512",
            "ES256", "ES384", "ES512",
            "EdDSA",
        )

        fun normalizeScopes(rawScopes: String?): String {
            val parts = (rawScopes ?: OidcConfig.DEFAULT_SCOPES)
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .toMutableList()
            if ("openid" !in parts) {
                parts.add(0, "openid")
            }
            return parts.distinct().joinToString(" ")
        }

        fun computeCodeChallengeS256(codeVerifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(codeVerifier.toByteArray(StandardCharsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        fun decodeBase64Url(input: String): ByteArray = Base64.getUrlDecoder().decode(input)
    }
}
