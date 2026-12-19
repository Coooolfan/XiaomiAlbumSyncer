package com.coooolfan.xiaomialbumsyncer.model.dto

import com.coooolfan.xiaomialbumsyncer.model.CloudProvider
import com.coooolfan.xiaomialbumsyncer.model.ProviderAccount
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

internal val xiaomiCredentialsMapper = jacksonObjectMapper()

internal fun generateXiaomiDeviceId(): String = "wb_" + UUID.randomUUID().toString()

internal fun readXiaomiPassToken(credentials: String): String =
    xiaomiCredentialsMapper.readTree(credentials).get("passToken")?.asText()
        ?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("小米账号缺少 passToken")

internal fun readXiaomiDeviceId(credentials: String): String? =
    xiaomiCredentialsMapper.readTree(credentials).get("deviceId")?.asText()
        ?.takeIf { it.isNotBlank() }

internal fun writeXiaomiCredentials(passToken: String, deviceId: String? = null): String {
    val payload = linkedMapOf("passToken" to passToken)
    if (!deviceId.isNullOrBlank()) {
        payload["deviceId"] = deviceId
    }
    return xiaomiCredentialsMapper.writeValueAsString(payload)
}

/** 小米登录输入；凭据只写入，不通过账号 API 返回。 */
data class XiaomiAccountInput(val nickname: String, val passToken: String, val userId: String) {
    fun toEntity(id: Long? = null, deviceId: String? = null): ProviderAccount = ProviderAccount {
        if (id != null) this.id = id
        provider = CloudProvider.XIAOMI
        nickname = this@XiaomiAccountInput.nickname
        userId = this@XiaomiAccountInput.userId
        val resolvedDeviceId = deviceId ?: if (id == null) generateXiaomiDeviceId() else null
        credentials = writeXiaomiCredentials(passToken, resolvedDeviceId)
    }
}
