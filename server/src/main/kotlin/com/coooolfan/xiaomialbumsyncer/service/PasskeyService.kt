package com.coooolfan.xiaomialbumsyncer.service

import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.model.*
import com.coooolfan.xiaomialbumsyncer.utils.objectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.webauthn4j.WebAuthnManager
import com.webauthn4j.converter.AttestedCredentialDataConverter
import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.credential.CredentialRecordImpl
import com.webauthn4j.data.*
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import com.webauthn4j.data.client.Origin
import com.webauthn4j.data.client.challenge.DefaultChallenge
import com.webauthn4j.server.ServerProperty
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.desc
import org.babyfish.jimmer.sql.kt.ast.expression.eq
import org.babyfish.jimmer.sql.kt.ast.expression.lt
import org.noear.solon.Solon
import org.noear.solon.annotation.Inject
import org.noear.solon.annotation.Managed
import org.noear.solon.core.handle.Context
import java.security.SecureRandom
import java.util.*

@Managed
class PasskeyService(
    private val sql: KSqlClient,
    private val systemConfigService: SystemConfigService,
    private val authPolicyService: AuthPolicyService,
) {
    @Inject($$"${solon.app.webauthn.rpId:localhost}")
    private lateinit var rpId: String

    @Inject($$"${solon.app.webauthn.rpName:XiaomiAlbumSyncer}")
    private lateinit var rpName: String

    private val webAuthnManager = WebAuthnManager.createNonStrictWebAuthnManager()
    private val secureRandom = SecureRandom()
    private val objectConverter = ObjectConverter()
    private val attestedCredentialDataConverter = AttestedCredentialDataConverter(objectConverter)
    private val supportedCoseAlgs = listOf(
        COSEAlgorithmIdentifier.ES256,
        COSEAlgorithmIdentifier.RS256
    )
    private val supportedPubKeyCredParams = supportedCoseAlgs.map {
        PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, it)
    }
    private val supportedPubKeyCredParamsResponse = supportedCoseAlgs.map {
        PubKeyCredParam("public-key", it.value.toInt())
    }

    companion object {
        private const val CHALLENGE_TIMEOUT_MS = 5 * 60 * 1000L  // 5 分钟
        private const val USER_ID = "xiaomi-album-syncer-user"
    }

    // ==================== 注册流程 ====================

    fun startRegistration(password: String): PasskeyRegisterStartResponse {
        // 1. 校验密码（不受密码登录开关影响）
        systemConfigService.verifyPassword(password)

        // 2. 清理过期挑战并生成保存新挑战
        cleanExpiredChallenges()
        val (sessionId, challenge) = createAndSaveChallenge("registration")

        // 3. 获取已有凭据 ID（用于排除）
        val existingCredentials = loadCredentialDescriptors()

        return PasskeyRegisterStartResponse(
            sessionId = sessionId,
            challenge = challenge,
            rpId = rpId,
            rpName = rpName,
            userId = Base64.getUrlEncoder().withoutPadding().encodeToString(USER_ID.toByteArray()),
            userName = "XiaomiAlbumSyncer",
            userDisplayName = "XiaomiAlbumSyncer",
            pubKeyCredParams = supportedPubKeyCredParamsResponse,
            authenticatorSelection = AuthenticatorSelection(
                authenticatorAttachment = null,
                residentKey = "preferred",
                userVerification = "required"
            ),
            timeout = CHALLENGE_TIMEOUT_MS,
            attestation = "none",
            excludeCredentials = existingCredentials
        )
    }

    fun finishRegistration(request: PasskeyRegisterFinishRequest): PasskeyCredentialInfo {
        // 1. 获取并校验挑战
        val challengeRecord = verifyChallenge(request.sessionId, "registration")

        // 2. 解析证明响应
        val clientDataJSON = Base64.getUrlDecoder().decode(request.response.clientDataJSON)
        val attestationObject = Base64.getUrlDecoder().decode(request.response.attestationObject)

        // 3. 使用 webauthn4j 校验
        val registrationRequest = RegistrationRequest(
            attestationObject,
            clientDataJSON,
            request.clientExtensionResults?.keys?.toSet() ?: emptySet()
        )

        val registrationParameters = RegistrationParameters(
            buildServerProperty(challengeRecord.challenge),
            supportedPubKeyCredParams,
            true,
            true
        )

        val registrationData = webAuthnManager.verify(registrationRequest, registrationParameters)

        // 4. 保存凭据
        val attestedCredentialData = registrationData.attestationObject!!
            .authenticatorData.attestedCredentialData!!

        val credentialId = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(attestedCredentialData.credentialId)

        val now = System.currentTimeMillis()

        sql.saveCommand(PasskeyCredential {
            id = credentialId
            name = request.credentialName
            publicKeyCose = attestedCredentialDataConverter.convert(attestedCredentialData)
            signCount = registrationData.attestationObject!!.authenticatorData.signCount
            transports = request.response.transports?.let { Solon.context().objectMapper.writeValueAsString(it) }
            attestationFmt = registrationData.attestationObject!!.attestationStatement.format
            aaguid = attestedCredentialData.aaguid.value?.toString()
            createdAt = now
            lastUsedAt = null
        }, SaveMode.INSERT_ONLY).execute()

        // 5. 删除已使用的挑战
        sql.deleteById(WebAuthnChallenge::class, request.sessionId)

        return PasskeyCredentialInfo(
            id = credentialId,
            name = request.credentialName,
            createdAt = now,
            lastUsedAt = null,
            transports = request.response.transports
        )
    }

    // ==================== 认证流程 ====================

    fun startAuthentication(): PasskeyAuthStartResponse {
        if (!authPolicyService.isPasskeyLoginEnabled()) {
            throw BadRequestException("Passkey login is disabled")
        }

        // 1. 清理过期挑战
        cleanExpiredChallenges()

        // 2. 获取全部已注册凭据
        val credentials = loadCredentialDescriptors()

        if (credentials.isEmpty()) {
            throw IllegalStateException("No Passkey registered")
        }

        // 3. 生成挑战与会话 ID 并保存
        val (sessionId, challenge) = createAndSaveChallenge("authentication")

        return PasskeyAuthStartResponse(
            sessionId = sessionId,
            challenge = challenge,
            rpId = rpId,
            timeout = CHALLENGE_TIMEOUT_MS,
            userVerification = "required",
            allowCredentials = credentials
        )
    }

    fun finishAuthentication(request: PasskeyAuthFinishRequest) {
        if (!authPolicyService.isPasskeyLoginEnabled()) {
            throw BadRequestException("Passkey login is disabled")
        }

        // 1. 获取并校验挑战
        val challengeRecord = verifyChallenge(request.sessionId, "authentication")

        // 2. 查找凭据
        val credential = sql.findById(PasskeyCredential::class, request.id)
            ?: throw IllegalStateException("Credential not found")

        // 3. 解析认证响应
        val credentialId = Base64.getUrlDecoder().decode(request.id)
        val clientDataJSON = Base64.getUrlDecoder().decode(request.response.clientDataJSON)
        val authenticatorData = Base64.getUrlDecoder().decode(request.response.authenticatorData)
        val signature = Base64.getUrlDecoder().decode(request.response.signature)

        // 4. 使用 webauthn4j 校验
        val authenticationRequest = AuthenticationRequest(
            credentialId,
            request.response.userHandle?.let { Base64.getUrlDecoder().decode(it) },
            authenticatorData,
            clientDataJSON,
            null,
            signature
        )

        // 基于存储数据重建验证器
        val attestedCredentialData = attestedCredentialDataConverter.convert(credential.publicKeyCose)
        val transports = decodeTransports(credential.transports)
            ?.map { AuthenticatorTransport.create(it) }
            ?.toSet()

        val credentialRecord = CredentialRecordImpl(
            null,
            null,
            null,
            null,
            credential.signCount,
            attestedCredentialData,
            null,
            null,
            null,
            transports
        )

        val authenticationParameters = AuthenticationParameters(
            buildServerProperty(challengeRecord.challenge),
            credentialRecord,
            listOf(credentialId),
            true,
            true
        )

        val authenticationData = webAuthnManager.verify(authenticationRequest, authenticationParameters)

        // 5. 更新计数器与最后使用时间
        val now = System.currentTimeMillis()
        sql.createUpdate(PasskeyCredential::class) {
            set(table.signCount, authenticationData.authenticatorData!!.signCount)
            set(table.lastUsedAt, now)
            where(table.id eq request.id)
        }.execute()

        // 6. 删除已使用的挑战
        sql.deleteById(WebAuthnChallenge::class, request.sessionId)
    }

    // ==================== 管理 ====================

    fun listCredentials(): List<PasskeyCredentialInfo> {
        return sql.createQuery(PasskeyCredential::class) {
            orderBy(table.createdAt.desc())
            select(table)
        }.execute().map { cred ->
            PasskeyCredentialInfo(
                id = cred.id,
                name = cred.name,
                createdAt = cred.createdAt,
                lastUsedAt = cred.lastUsedAt,
                transports = decodeTransports(cred.transports)
            )
        }
    }

    fun deleteCredential(credentialId: String) {
        val existing = sql.findById(PasskeyCredential::class, credentialId) ?: return
        val remaining = (authPolicyService.countPasskeys() - 1L).coerceAtLeast(0L)
        authPolicyService.assertCanDeletePasskey(remaining)
        sql.deleteById(PasskeyCredential::class, existing.id)
    }

    fun updateCredentialName(credentialId: String, name: String) {
        sql.createUpdate(PasskeyCredential::class) {
            set(table.name, name)
            where(table.id eq credentialId)
        }.execute()
    }

    fun hasPasskeys(): Boolean {
        if (!authPolicyService.isPasskeyLoginEnabled()) return false
        return sql.executeQuery(PasskeyCredential::class) { selectCount() }[0] > 0
    }

    private fun createAndSaveChallenge(type: String): Pair<String, String> {
        val challengeBytes = ByteArray(32)
        secureRandom.nextBytes(challengeBytes)
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes)
        val sessionId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        sql.saveCommand(WebAuthnChallenge {
            id = sessionId
            this.challenge = challenge
            this.type = type
            createdAt = now
            expiresAt = now + CHALLENGE_TIMEOUT_MS
        }, SaveMode.INSERT_ONLY).execute()
        return sessionId to challenge
    }

    private fun verifyChallenge(sessionId: String, expectedType: String): WebAuthnChallenge {
        val challengeRecord = sql.findById(WebAuthnChallenge::class, sessionId)
            ?: throw IllegalStateException("Session expired or invalid")
        if (challengeRecord.expiresAt < System.currentTimeMillis()) {
            sql.deleteById(WebAuthnChallenge::class, sessionId)
            throw IllegalStateException("Session expired")
        }
        if (challengeRecord.type != expectedType) {
            throw IllegalStateException("Session type mismatch")
        }
        return challengeRecord
    }

    private fun loadCredentialDescriptors(): List<CredentialDescriptor> =
        sql.executeQuery(PasskeyCredential::class) { select(table) }.map { cred ->
            CredentialDescriptor(
                type = "public-key",
                id = cred.id,
                transports = decodeTransports(cred.transports)
            )
        }

    private fun decodeTransports(transports: String?): List<String>? =
        transports?.let { Solon.context().objectMapper.readValue<List<String>>(it) }

    private fun buildServerProperty(challenge: String): ServerProperty =
        ServerProperty.builder()
            .origin(resolveOrigin())
            .rpId(rpId)
            .challenge(DefaultChallenge(Base64.getUrlDecoder().decode(challenge)))
            .build()

    private fun cleanExpiredChallenges() {
        val now = System.currentTimeMillis()
        sql.createDelete(WebAuthnChallenge::class) {
            where(table.expiresAt lt now)
        }.execute()
    }

    private fun resolveOrigin(): Origin {
        val ctx = Context.current()
        val headerOrigin = ctx?.header("Origin")
        if (!headerOrigin.isNullOrBlank() && headerOrigin != "null") {
            return Origin(headerOrigin)
        }
        val scheme = ctx?.uri()?.scheme
            ?: if (ctx?.isSecure == true) "https" else if (ctx != null) "http" else "https"
        val host = ctx?.header("Host") ?: rpId
        return Origin("$scheme://$host")
    }
}

// ==================== DTO 定义 ====================

data class PasskeyRegisterStartResponse(
    val sessionId: String,
    val challenge: String,
    val rpId: String,
    val rpName: String,
    val userId: String,
    val userName: String,
    val userDisplayName: String,
    val pubKeyCredParams: List<PubKeyCredParam>,
    val authenticatorSelection: AuthenticatorSelection,
    val timeout: Long,
    val attestation: String,
    val excludeCredentials: List<CredentialDescriptor>
)

data class PubKeyCredParam(
    val type: String,
    val alg: Int
)

data class AuthenticatorSelection(
    val authenticatorAttachment: String?,
    val residentKey: String,
    val userVerification: String
)

data class CredentialDescriptor(
    val type: String,
    val id: String,
    val transports: List<String>?
)

data class PasskeyRegisterFinishRequest(
    val sessionId: String,
    val credentialName: String,
    val id: String,
    val rawId: String,
    val type: String,
    val response: AuthenticatorAttestationResponse,
    val authenticatorAttachment: String?,
    val clientExtensionResults: Map<String, Any>?
)

data class AuthenticatorAttestationResponse(
    val clientDataJSON: String,
    val attestationObject: String,
    val transports: List<String>?
)

data class PasskeyAuthStartResponse(
    val sessionId: String,
    val challenge: String,
    val rpId: String,
    val timeout: Long,
    val userVerification: String,
    val allowCredentials: List<CredentialDescriptor>
)

data class PasskeyAuthFinishRequest(
    val sessionId: String,
    val id: String,
    val rawId: String,
    val type: String,
    val response: AuthenticatorAssertionResponse,
    val authenticatorAttachment: String?,
    val clientExtensionResults: Map<String, Any>?
)

data class AuthenticatorAssertionResponse(
    val clientDataJSON: String,
    val authenticatorData: String,
    val signature: String,
    val userHandle: String?
)

data class PasskeyCredentialInfo(
    val id: String,
    val name: String,
    val createdAt: Long,
    val lastUsedAt: Long?,
    val transports: List<String>?
)

data class PasskeyUpdateNameRequest(
    val name: String
)

data class HasPasskeysResponse(
    val available: Boolean
)
