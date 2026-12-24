package com.coooolfan.xiaomialbumsyncer.controller

import cn.dev33.satoken.annotation.SaCheckLogin
import com.coooolfan.xiaomialbumsyncer.service.AuthMethodsResponse
import com.coooolfan.xiaomialbumsyncer.service.AuthPolicyService
import com.coooolfan.xiaomialbumsyncer.service.AuthSettingsResponse
import com.coooolfan.xiaomialbumsyncer.service.AuthSettingsUpdateRequest
import org.babyfish.jimmer.client.meta.Api
import org.noear.solon.annotation.Body
import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.core.handle.MethodType

@Api
@Controller
@Mapping("/api/auth")
class AuthController(
    private val authPolicyService: AuthPolicyService,
) {
    @Api
    @Mapping("/methods", method = [MethodType.GET])
    fun getAuthMethods(): AuthMethodsResponse {
        return authPolicyService.getAuthMethods()
    }

    @Api
    @Mapping("/settings", method = [MethodType.GET])
    @SaCheckLogin
    fun getAuthSettings(): AuthSettingsResponse {
        return authPolicyService.getAuthSettings()
    }

    @Api
    @Mapping("/settings", method = [MethodType.POST])
    @SaCheckLogin
    fun updateAuthSettings(@Body request: AuthSettingsUpdateRequest): AuthSettingsResponse {
        return authPolicyService.updateAuthSettings(request)
    }
}
