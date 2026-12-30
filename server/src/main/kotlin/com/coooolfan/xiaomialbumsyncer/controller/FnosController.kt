package com.coooolfan.xiaomialbumsyncer.controller

import cn.dev33.satoken.annotation.SaCheckLogin
import com.coooolfan.xiaomialbumsyncer.config.AppRuntimeConfig
import com.coooolfan.xiaomialbumsyncer.platform.fnos.FnosOpenApiClient
import com.coooolfan.xiaomialbumsyncer.service.MountPathService
import org.babyfish.jimmer.client.meta.Api
import org.noear.solon.annotation.Body
import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.core.handle.MethodType

@Api
@Controller
@Mapping("/api/fnos")
class FnosController(
    private val runtimeConfig: AppRuntimeConfig,
    private val fnosOpenApiClient: FnosOpenApiClient,
    private val mountPathService: MountPathService,
) {
    @Api
    @Mapping("/shared-folders", method = [MethodType.GET])
    @SaCheckLogin
    fun getSharedFolders(): FnosSharedFoldersResponse {
        if (!runtimeConfig.isFnos) {
            return FnosSharedFoldersResponse(available = false, paths = emptyList())
        }

        val livePaths = fnosOpenApiClient.getSharedAccessibleFolders()
        if (livePaths != null) {
            return FnosSharedFoldersResponse(available = true, paths = livePaths)
        }

        return FnosSharedFoldersResponse(
            available = false,
            paths = mountPathService.resolveTrimAccessiblePaths(),
        )
    }

    @Api
    @Mapping("/convert-paths", method = [MethodType.POST])
    @SaCheckLogin
    fun convertPaths(@Body request: FnosConvertPathsRequest): FnosConvertPathsResponse {
        if (!runtimeConfig.isFnos || request.paths.isEmpty()) {
            return FnosConvertPathsResponse(available = false, items = emptyList())
        }

        val converted = fnosOpenApiClient.convertPaths(request.paths, request.language)
            ?: return FnosConvertPathsResponse(available = false, items = emptyList())

        return FnosConvertPathsResponse(
            available = true,
            items = converted.entries.map { (path, semanticPath) ->
                FnosConvertedPathItem(path = path, semanticPath = semanticPath)
            },
        )
    }
}

data class FnosSharedFoldersResponse(
    val available: Boolean,
    val paths: List<String>,
)

data class FnosConvertPathsRequest(
    val paths: List<String>,
    val language: String = FnosOpenApiClient.DEFAULT_LANGUAGE,
)

data class FnosConvertedPathItem(
    val path: String,
    val semanticPath: String,
)

data class FnosConvertPathsResponse(
    val available: Boolean,
    val items: List<FnosConvertedPathItem>,
)
