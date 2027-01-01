package com.coooolfan.xiaomialbumsyncer

import com.coooolfan.xiaomialbumsyncer.platform.AppPlatform
import org.babyfish.jimmer.client.EnableImplicitApi
import org.noear.solon.Solon
import org.noear.solon.annotation.SolonMain
import org.noear.solon.scheduling.annotation.EnableScheduling
import java.net.InetAddress
import java.net.ServerSocket

@EnableImplicitApi
@SolonMain
@EnableScheduling
class App {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            Solon.start(App::class.java, args) { app ->
                val unixSocket = !app.cfg().get("solon.app.unix-socket").isNullOrBlank()
                val platform = app.cfg().get("solon.app.platform")?.trim()
                if (platform.equals(AppPlatform.UGOS.wireValue, ignoreCase = true)) {
                    require(!unixSocket) { "UGOS 使用本机 HTTP 网关" }
                    app.cfg().setProperty("server.host", "127.0.0.1")
                } else if (unixSocket) {
                    val port = ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }
                    app.cfg().setProperty("server.host", "127.0.0.1")
                    app.cfg().setProperty("server.port", port.toString())
                }
            }
        }
    }
}
