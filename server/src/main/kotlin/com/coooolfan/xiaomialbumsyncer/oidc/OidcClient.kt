package com.coooolfan.xiaomialbumsyncer.oidc

import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.model.OidcConfig
import com.coooolfan.xiaomialbumsyncer.utils.client
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.Credentials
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

    private val httpClient: OkHttpClient = client().newBuilder()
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

    private enum class JwsAlg(
        val kty: String,
        val jcaAlg: String,
        val pss: PSSParameterSpec? = null,
        val ecCrv: String? = null,
        val ecStdName: String? = null,
    ) {
        RS256("RSA", "SHA256withRSA"),
        RS384("RSA", "SHA384withRSA"),
        RS512("RSA", "SHA512withRSA"),
        PS256("RSA", "RSASSA-PSS", PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1)),
        PS384("RSA", "RSASSA-PSS", PSSParameterSpec("SHA-384", "MGF1", MGF1ParameterSpec.SHA384, 48, 1)),
        PS512("RSA", "RSASSA-PSS", PSSParameterSpec("SHA-512", "MGF1", MGF1ParameterSpec.SHA512, 64, 1)),
        ES256("EC", "SHA256withECDSAinP1363Format", ecCrv = "P-256", ecStdName = "secp256r1"),
        ES384("EC", "SHA384withECDSAinP1363Format", ecCrv = "P-384", ecStdName = "secp384r1"),
        ES512("EC", "SHA512withECDSAinP1363Format", ecCrv = "P-521", ecStdName = "secp521r1"),
        EdDSA("OKP", "EdDSA");

        companion object {
            fun fromHeader(alg: String): JwsAlg? = entries.find { it.name == alg }
        }
    }

    private val discoveryCache = ConcurrentHashMap<String, CacheEntry<OidcDiscoveryDocument>>()
    private val jwksCache = ConcurrentHashMap<String, CacheEntry<List<JsonNode>>>()

    fun fetchDiscovery(issuerUrl: String, forceRefresh: Boolean = false): OidcDiscoveryDocument {
        val normalized = OidcConfig.normalizeIssuerUrl(issuerUrl)
        if (normalized.isEmpty()) {
            throw BadRequestException("Issuer URL 不能为空")
        }
        normalized.toHttpUrlOrNull() ?: throw BadRequestException("Issuer URL 格式无效")

        return getOrLoad(discoveryCache, normalized, forceRefresh) {
            val root = getJson("$normalized${OidcConfig.DISCOVERY_SUFFIX}", "获取 OIDC Discovery 文档失败")
            val authMethods = root.path("token_endpoint_auth_methods_supported")
                .takeIf { it.isArray }
                ?.mapNotNull { it.asText(null)?.takeIf(String::isNotBlank) }
                ?: emptyList()

            val doc = OidcDiscoveryDocument(
                issuer = root.requiredText("issuer"),
                authorizationEndpoint = root.requiredText("authorization_endpoint"),
                tokenEndpoint = root.requiredText("token_endpoint"),
                jwksUri = root.requiredText("jwks_uri"),
                userinfoEndpoint = root.optionalText("userinfo_endpoint"),
                tokenEndpointAuthMethodsSupported = authMethods,
            )
            if (OidcConfig.normalizeIssuerUrl(doc.issuer) != normalized) {
                throw IllegalStateException("OIDC Discovery 返回的 issuer (${doc.issuer}) 与配置的 Issuer URL ($normalized) 不一致")
            }
            doc
        }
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

        return baseUrl.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", config.clientId.trim())
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("scope", normalizeScopes(config.scopes))
            .addQueryParameter("state", state)
            .addQueryParameter("nonce", nonce)
            .addQueryParameter("code_challenge", computeCodeChallengeS256(codeVerifier))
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
            requestBuilder.header("Authorization", Credentials.basic(encodedId, encodedSecret, StandardCharsets.UTF_8))
        }

        val root = executeJsonRequest(requestBuilder.build(), "向 OIDC 提供商换取令牌失败")
        val idToken = root.optionalText("id_token")
            ?: throw IllegalStateException("OIDC 令牌响应缺少 id_token")
        return OidcTokenResponse(idToken = idToken, accessToken = root.optionalText("access_token"))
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

        val algName = headerJson.optionalText("alg")
            ?: throw IllegalStateException("ID Token 缺少签名算法")
        val jwsAlg = JwsAlg.fromHeader(algName)
            ?: throw IllegalStateException("不支持的 ID Token 签名算法: $algName")
        val kid = headerJson.optionalText("kid")

        verifySignature(discovery.jwksUri, jwsAlg, kid, signingInput, signatureBytes)

        val tokenIssuer = payloadJson.optionalText("iss")
            ?: throw IllegalStateException("ID Token 缺少 iss 声明")
        if (tokenIssuer != discovery.issuer) {
            throw IllegalStateException("ID Token 的 iss 与提供商不匹配")
        }

        verifyAudience(payloadJson, config.clientId.trim())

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

        if (payloadJson.optionalText("nonce") != expectedNonce) {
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
            issuer = OidcConfig.normalizeIssuerUrl(discovery.issuer),
            subject = subject,
            name = name,
            email = email,
            username = username,
        )
    }

    private fun fetchUserInfo(userinfoEndpoint: String, accessToken: String, expectedSub: String): JsonNode? =
        try {
            val root = getJson(userinfoEndpoint, "获取 OIDC UserInfo 失败", bearerToken = accessToken)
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
        if (audiences.size > 1 && payload.optionalText("azp") != clientId) {
            throw IllegalStateException("ID Token 包含多个 aud 时 azp 必须匹配当前 Client ID")
        }
    }

    private fun verifySignature(
        jwksUri: String,
        alg: JwsAlg,
        kid: String?,
        signingInput: ByteArray,
        signatureBytes: ByteArray,
    ) {
        var candidates = selectCandidateKeys(fetchJwks(jwksUri, forceRefresh = false), alg, kid)
        if (candidates.isEmpty()) {
            candidates = selectCandidateKeys(fetchJwks(jwksUri, forceRefresh = true), alg, kid)
        }
        if (candidates.isEmpty()) {
            throw IllegalStateException("在 JWKS 中未找到匹配的公钥 (alg=${alg.name}, kid=${kid ?: "<none>"})")
        }

        val verified = candidates.any { jwk ->
            try {
                verifyWithKey(jwkToPublicKey(jwk, alg), alg, signingInput, signatureBytes)
            } catch (e: Exception) {
                log.debug("候选 JWK 验签失败: ${e.message}")
                false
            }
        }
        if (!verified) {
            throw IllegalStateException("ID Token 签名校验失败")
        }
    }

    private fun fetchJwks(jwksUri: String, forceRefresh: Boolean): List<JsonNode> =
        getOrLoad(jwksCache, jwksUri, forceRefresh) {
            val keysNode = getJson(jwksUri, "获取 OIDC JWKS 公钥集失败").path("keys")
            if (!keysNode.isArray) {
                throw IllegalStateException("JWKS 响应缺少 keys 数组")
            }
            keysNode.toList()
        }

    private fun selectCandidateKeys(keys: List<JsonNode>, alg: JwsAlg, kid: String?): List<JsonNode> =
        keys.filter { key ->
            val keyUse = key.optionalText("use")
            val keyAlg = key.optionalText("alg")
            key.optionalText("kty") == alg.kty &&
                (keyUse == null || keyUse == "sig") &&
                (keyAlg == null || keyAlg == alg.name) &&
                (kid == null || key.optionalText("kid") == kid)
        }

    private fun jwkToPublicKey(jwk: JsonNode, alg: JwsAlg): PublicKey = when (val kty = jwk.requiredText("kty")) {
        "RSA" -> {
            val n = BigInteger(1, decodeBase64Url(jwk.requiredText("n")))
            val e = BigInteger(1, decodeBase64Url(jwk.requiredText("e")))
            KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e))
        }

        "EC" -> {
            val crv = jwk.requiredText("crv")
            val expectedCrv = alg.ecCrv ?: throw IllegalStateException("不支持的 EC 算法: ${alg.name}")
            if (crv != expectedCrv) {
                throw IllegalStateException("JWK 曲线 $crv 与算法 ${alg.name} 不匹配")
            }
            val x = BigInteger(1, decodeBase64Url(jwk.requiredText("x")))
            val y = BigInteger(1, decodeBase64Url(jwk.requiredText("y")))
            val params = AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec(alg.ecStdName!!))
            }.getParameterSpec(ECParameterSpec::class.java)
            KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        }

        "OKP" -> {
            val crv = jwk.requiredText("crv")
            if (crv != "Ed25519" && crv != "Ed448") {
                throw IllegalStateException("不支持的 OKP 曲线: $crv")
            }
            val copy = decodeBase64Url(jwk.requiredText("x"))
            if (copy.isEmpty()) {
                throw IllegalStateException("OKP 公钥 x 为空")
            }
            val xOdd = (copy[copy.lastIndex].toInt() and 0x80) != 0
            copy[copy.lastIndex] = (copy[copy.lastIndex].toInt() and 0x7F).toByte()
            copy.reverse()
            val spec = EdECPublicKeySpec(NamedParameterSpec(crv), EdECPoint(xOdd, BigInteger(1, copy)))
            KeyFactory.getInstance(crv).generatePublic(spec)
        }

        else -> throw IllegalStateException("不支持的 JWK 类型: $kty")
    }

    private fun verifyWithKey(
        publicKey: PublicKey,
        alg: JwsAlg,
        signingInput: ByteArray,
        signatureBytes: ByteArray,
    ): Boolean {
        val signature = Signature.getInstance(alg.jcaAlg)
        alg.pss?.let(signature::setParameter)
        signature.initVerify(publicKey)
        signature.update(signingInput)
        return signature.verify(signatureBytes)
    }

    private fun shouldUseClientSecretBasic(discovery: OidcDiscoveryDocument): Boolean {
        val methods = discovery.tokenEndpointAuthMethodsSupported
        return methods.isEmpty() || "client_secret_basic" in methods || "client_secret_post" !in methods
    }

    private fun <T> getOrLoad(
        cache: ConcurrentHashMap<String, CacheEntry<T>>,
        key: String,
        forceRefresh: Boolean,
        loader: () -> T,
    ): T {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cache[key]?.takeIf { it.expiresAt > now }?.let { return it.value }
        }
        return loader().also { cache[key] = CacheEntry(it, now + CACHE_TTL_MS) }
    }

    private fun getJson(url: String, errorPrefix: String, bearerToken: String? = null): JsonNode {
        val builder = Request.Builder().url(url).header("Accept", "application/json").get()
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer $bearerToken")
        }
        return executeJsonRequest(builder.build(), errorPrefix)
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
            listOfNotNull(node.optionalText("error"), node.optionalText("error_description"))
                .joinToString(": ")
                .takeIf { it.isNotBlank() }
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
        private const val CACHE_TTL_MS = 10 * 60 * 1000L
        private const val CLOCK_SKEW_SECONDS = 60L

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

        private fun decodeBase64Url(input: String): ByteArray = Base64.getUrlDecoder().decode(input)
    }
}
