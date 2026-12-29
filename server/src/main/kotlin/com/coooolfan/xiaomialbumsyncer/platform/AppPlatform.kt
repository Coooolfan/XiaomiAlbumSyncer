package com.coooolfan.xiaomialbumsyncer.platform

enum class AppPlatform(val wireValue: String) {
    STANDALONE("standalone"),
    FNOS("fnos");

    val isGatewayAuth: Boolean
        get() = this == FNOS

    companion object {
        fun fromWireValue(raw: String?): AppPlatform {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return STANDALONE
            return entries.firstOrNull { it.wireValue == normalized }
                ?: throw IllegalArgumentException(
                    "Unsupported APP_PLATFORM '$raw'. Supported values: ${entries.joinToString { it.wireValue }}"
                )
        }
    }
}
