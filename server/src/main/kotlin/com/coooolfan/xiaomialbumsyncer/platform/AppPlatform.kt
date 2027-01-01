package com.coooolfan.xiaomialbumsyncer.platform

enum class AppPlatform(val wireValue: String) {
    STANDALONE("standalone"),
    FNOS("fnos"),
    UGOS("ugos");

    val isGatewayAuth: Boolean
        get() = this == FNOS || this == UGOS
}
