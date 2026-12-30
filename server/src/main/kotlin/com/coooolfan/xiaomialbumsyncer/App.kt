package com.coooolfan.xiaomialbumsyncer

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
                if (!app.cfg().get("solon.app.unix-socket").isNullOrBlank()) {
                    val port = ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }
                    app.cfg().setProperty("server.host", "127.0.0.1")
                    app.cfg().setProperty("server.port", port.toString())
                }
            }
        }
    }
}
