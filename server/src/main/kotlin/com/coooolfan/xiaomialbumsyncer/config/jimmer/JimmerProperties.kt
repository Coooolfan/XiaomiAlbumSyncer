package com.coooolfan.xiaomialbumsyncer.config.jimmer

import org.babyfish.jimmer.client.generator.openapi.OpenApiProperties
import org.babyfish.jimmer.client.generator.ts.NullRenderMode
import org.noear.solon.annotation.Managed

@Managed
class JimmerProperties {
    val uriPrefix: String? = null
    val errorHttpStatus: Int = 500
    val openApiRefPath: String = "/api/openapi.yml"
    val openApiProperties: OpenApiProperties = OpenApiProperties.newBuilder(null)
        .setInfo(
            OpenApiProperties.newInfoBuilder(null)
                .setTitle("<`jimmer.client.openapi.properties.info.title` is unspecified>")
                .setDescription("<`jimmer.client.openapi.properties.info.description` is unspecified>")
                .setVersion("<`jimmer.client.openapi.properties.info.version` is unspecified>")
                .build()
        )
        .build()

    val tsIndent: Int = 4
    val tsMutable: Boolean = false
    val tsApiName: String = "Api"
    val tsNullRenderMode: NullRenderMode = NullRenderMode.UNDEFINED
    val tsEnumTsStyle: Boolean = false
}
