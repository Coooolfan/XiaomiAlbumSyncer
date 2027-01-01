package com.coooolfan.xiaomialbumsyncer.controller

import cn.dev33.satoken.annotation.SaCheckLogin
import com.coooolfan.xiaomialbumsyncer.platform.ugos.UgosStorage
import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.core.handle.MethodType

@Controller
@Mapping("/api/ugos")
class UgosController(private val storage: UgosStorage) {
    @SaCheckLogin
    @Mapping("/shared-folders", method = [MethodType.GET])
    fun sharedFolders(): Map<String, Any> {
        val folders = storage.mappings()
        return mapOf(
            "paths" to folders.map { it.path.toString() },
            "labels" to folders.associate { it.path.toString() to it.label },
        )
    }
}
