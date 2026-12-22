package com.coooolfan.xiaomialbumsyncer.config.jimmer

import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.annotation.Param
import org.noear.solon.core.handle.Context
import java.net.URLEncoder
import java.nio.charset.StandardCharsets


@Controller
class OpenApiUiController(private val properties: JimmerProperties) {
    @Mapping("/api/openapi.html")
    fun download(
        @Param(name = "groups", required = false) groups: String?, ctx: Context
    ) {
        ctx.contentType("text/html;charset=utf-8")
        ctx.render(html(groups))
        ctx.flush()
    }

    private fun html(groups: String?): String {
        val refPath = if (!groups.isNullOrEmpty()) {
            "${properties.openApiRefPath}?groups=${URLEncoder.encode(groups, StandardCharsets.UTF_8)}"
        } else {
            properties.openApiRefPath
        }
        return indexHtmlTemplate.replace("\r\n", "\n") // Normalize line endings to LF
            .replace(
                $$"${openapi.css}", "https://unpkg.com/swagger-ui-dist@5.32.15/swagger-ui.css"
            ).replace(
                $$"${openapi.js}", "https://unpkg.com/swagger-ui-dist@5.32.15/swagger-ui-bundle.js"
            ).replace(
                $$"${openapi.refPath}", refPath
            )
    }


    private val indexHtmlTemplate = $$"""
        <!DOCTYPE html>
        <html lang="en">
        <head>
          <link rel="icon" href="./favicon.ico" type="image/x-icon">
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width, initial-scale=1" />
          <meta
            name="description"
            content="SwaggerUI"
          />
          <title>Jimmer-SwaggerUI</title>
          <link rel="stylesheet" href="${openapi.css}" />
        </head>
        <body>
        <div id="swagger-ui"></div>
        <script src="${openapi.js}" crossorigin></script>
        <script>
          window.onload = () => {
            window.ui = SwaggerUIBundle({
              url: '${openapi.refPath}',
              dom_id: '#swagger-ui',
            });
          };
        </script>
        </body>
        </html>
    """.trimIndent()
}