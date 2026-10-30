package com.coooolfan.xiaomialbumsyncer.model.dto

import com.coooolfan.xiaomialbumsyncer.exception.BadRequestException
import com.coooolfan.xiaomialbumsyncer.model.CloudProvider
import com.coooolfan.xiaomialbumsyncer.model.ProviderAccount
import com.coooolfan.xiaomialbumsyncer.utils.kotlinObjectMapper
import java.util.UUID

internal const val XIAOMI_STATE_UNVERIFIED = "UNVERIFIED"
internal const val XIAOMI_STATE_READY = "READY"
internal const val XIAOMI_STATE_SESSION_EXPIRED = "SESSION_EXPIRED"

internal fun generateXiaomiDeviceId(): String = "wb_" + UUID.randomUUID().toString()

internal fun readXiaomiPassToken(credentials: String): String =
    kotlinObjectMapper.readTree(credentials).get("passToken")?.asText()
        ?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("小米账号缺少 passToken")

internal fun readXiaomiDeviceId(credentials: String): String? =
    kotlinObjectMapper.readTree(credentials).get("deviceId")?.asText()
        ?.takeIf { it.isNotBlank() }

internal fun readXiaomiAuthState(credentials: String): String? =
    kotlinObjectMapper.readTree(credentials).get("state")?.asText()
        ?.takeIf { it.isNotBlank() }

internal fun writeXiaomiCredentials(
    passToken: String,
    deviceId: String? = null,
    state: String? = null,
    previous: String? = null,
): String {
    val payload = linkedMapOf<String, Any>("passToken" to passToken)
    previous?.let { kotlinObjectMapper.readTree(it).get("xiaomiE2ee") }?.let { payload["xiaomiE2ee"] = it }
    if (!deviceId.isNullOrBlank()) {
        payload["deviceId"] = deviceId
    }
    if (!state.isNullOrBlank()) {
        payload["state"] = state
    }
    return kotlinObjectMapper.writeValueAsString(payload)
}

/** 小米登录输入；凭据只写入，不通过账号 API 返回。更新时 passToken 留空表示保持不变。 */
data class XiaomiAccountInput(val nickname: String, val passToken: String? = null, val userId: String) {
    fun toEntity(
        id: Long? = null,
        deviceId: String? = null,
        state: String? = XIAOMI_STATE_UNVERIFIED,
    ): ProviderAccount {
        val resolvedPassToken = passToken?.trim().orEmpty()
        if (resolvedPassToken.isEmpty()) {
            throw BadRequestException("PassToken 不能为空")
        }
        return ProviderAccount {
            if (id != null) this.id = id
            provider = CloudProvider.XIAOMI
            nickname = this@XiaomiAccountInput.nickname
            userId = this@XiaomiAccountInput.userId
            val resolvedDeviceId = deviceId ?: if (id == null) generateXiaomiDeviceId() else null
            credentials = writeXiaomiCredentials(resolvedPassToken, resolvedDeviceId, state)
        }
    }
}
