package com.coooolfan.xiaomialbumsyncer.platform

enum class AppPlatform(val wireValue: String) {
    STANDALONE("standalone"),
    FNOS("fnos");

    val isGatewayAuth: Boolean
        get() = this == FNOS
}
