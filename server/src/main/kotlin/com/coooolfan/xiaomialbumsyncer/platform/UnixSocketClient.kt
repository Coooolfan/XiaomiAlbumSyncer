package com.coooolfan.xiaomialbumsyncer.platform

import com.coooolfan.xiaomialbumsyncer.utils.client
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol

/** Local HTTP transport. No DNS lookup, proxy or redirect may take a NAS request off the socket. */
internal fun unixSocketClient(timeoutMs: Long, path: () -> Path): OkHttpClient =
    client().newBuilder()
        .proxy(Proxy.NO_PROXY)
        .dns(Dns { listOf(InetAddress.getLoopbackAddress()) })
        .socketFactory(UnixDomainSocketFactory(path))
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

private class UnixDomainSocketFactory(private val pathProvider: () -> Path) : SocketFactory() {
    override fun createSocket(): Socket = UnixDomainSocket(pathProvider())
    override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        throw UnsupportedOperationException()
}

private class UnixDomainSocket(private val socketPath: Path) : Socket() {
    @Volatile
    private var channel: SocketChannel? = null

    @Volatile
    private var closed = false

    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
        channel = ch
        try {
            ch.connect(UnixDomainSocketAddress.of(socketPath))
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    override fun getInputStream(): InputStream =
        Channels.newInputStream(channel ?: throw IOException("Socket not connected"))

    override fun getOutputStream(): OutputStream =
        Channels.newOutputStream(channel ?: throw IOException("Socket not connected"))

    override fun shutdownInput() {
        channel?.shutdownInput()
    }

    override fun shutdownOutput() {
        channel?.shutdownOutput()
    }

    override fun isConnected(): Boolean = channel?.isConnected == true

    override fun isClosed(): Boolean = closed || channel?.isOpen == false

    override fun isInputShutdown(): Boolean = isClosed

    override fun isOutputShutdown(): Boolean = isClosed

    override fun setSoTimeout(timeout: Int) = Unit

    override fun getSoTimeout(): Int = 0

    override fun setTcpNoDelay(on: Boolean) = Unit

    override fun close() {
        closed = true
        try { channel?.close() } catch (_: IOException) {}
    }
}
