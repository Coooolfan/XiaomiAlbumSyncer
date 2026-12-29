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
        @Volatile
        internal var internalHttpPort: Int? = null

        @JvmStatic
        fun main(args: Array<String>) {
            val udsPath = resolveUnixSocketPath(args)
            val effectiveArgs = if (udsPath != null) {
                val port = ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { it.localPort }
                internalHttpPort = port
                args + arrayOf("--server.host=127.0.0.1", "--server.port=$port")
            } else {
                internalHttpPort = null
                args
            }
            Solon.start(App::class.java, effectiveArgs)
        }

        internal fun resolveUnixSocketPath(
            args: Array<String>,
            env: Map<String, String> = System.getenv(),
        ): String? {
            val fromArg = args.firstOrNull { it.startsWith("--solon.app.unix-socket=") }
                ?.substringAfter('=')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (fromArg != null) return fromArg
            return env["SERVER_UNIX_SOCKET"]?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}
