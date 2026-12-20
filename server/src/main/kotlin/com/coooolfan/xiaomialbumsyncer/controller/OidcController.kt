package com.coooolfan.xiaomialbumsyncer.controller

import cn.dev33.satoken.annotation.SaCheckLogin
import com.coooolfan.xiaomialbumsyncer.service.OidcAuthorizeResponse
import com.coooolfan.xiaomialbumsyncer.service.OidcBindStartRequest
import com.coooolfan.xiaomialbumsyncer.service.OidcBindingInfo
import com.coooolfan.xiaomialbumsyncer.service.OidcBindingRenameRequest
import com.coooolfan.xiaomialbumsyncer.service.OidcConfigUpdateRequest
import com.coooolfan.xiaomialbumsyncer.service.OidcConfigView
import com.coooolfan.xiaomialbumsyncer.service.OidcDiscoveryTestRequest
import com.coooolfan.xiaomialbumsyncer.service.OidcDiscoveryTestResponse
import com.coooolfan.xiaomialbumsyncer.service.OidcService
import org.babyfish.jimmer.client.meta.Api
import org.noear.solon.annotation.Body
import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.annotation.Param
import org.noear.solon.annotation.Path
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.MethodType

@Api
@Controller
@Mapping("/api/oidc")
class OidcController(
    private val service: OidcService,
) {
    @Api
    @Mapping("/config", method = [MethodType.GET])
    @SaCheckLogin
    fun getConfig(): OidcConfigView {
        return service.getConfig()
    }

    @Api
    @Mapping("/config", method = [MethodType.POST])
    @SaCheckLogin
    fun updateConfig(@Body request: OidcConfigUpdateRequest): OidcConfigView {
        return service.updateConfig(request)
    }

    @Api
    @Mapping("/config/test", method = [MethodType.POST])
    @SaCheckLogin
    fun testDiscovery(@Body request: OidcDiscoveryTestRequest): OidcDiscoveryTestResponse {
        return service.testDiscovery(request)
    }

    @Api
    @Mapping("/bindings", method = [MethodType.GET])
    @SaCheckLogin
    fun listBindings(): List<OidcBindingInfo> {
        return service.listBindings()
    }

    @Api
    @Mapping("/bind/start", method = [MethodType.POST])
    @SaCheckLogin
    fun startBind(@Body request: OidcBindStartRequest): OidcAuthorizeResponse {
        return service.startBind(request)
    }

    @Api
    @Mapping("/bindings/{bindingId}/name", method = [MethodType.POST])
    @SaCheckLogin
    fun renameBinding(@Path bindingId: Long, @Body request: OidcBindingRenameRequest) {
        service.renameBinding(bindingId, request.name)
    }

    @Api
    @Mapping("/bindings/{bindingId}", method = [MethodType.DELETE])
    @SaCheckLogin
    fun deleteBinding(@Path bindingId: Long) {
        service.deleteBinding(bindingId)
    }

    @Api
    @Mapping("/login/start", method = [MethodType.POST])
    fun startLogin(): OidcAuthorizeResponse {
        return service.startLogin()
    }

    @Mapping("/callback", method = [MethodType.GET])
    fun callback(
        ctx: Context,
        @Param(required = false) code: String?,
        @Param(required = false) state: String?,
        @Param(required = false) error: String?,
        @Param(name = "error_description", required = false) errorDescription: String?,
    ) {
        val target = service.handleCallback(
            code = code,
            stateId = state,
            error = error,
            errorDescription = errorDescription,
        )
        ctx.redirect(target, 302)
    }
}
