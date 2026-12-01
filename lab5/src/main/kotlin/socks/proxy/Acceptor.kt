package socks.proxy

import socks.eventloop.ChannelHandler
import socks.eventloop.EventLoop
import socks.util.Log
import socks.util.closeQuietly
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.SelectionKey
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

internal class Acceptor(
    private val loop: EventLoop,
    port: Int,
    private val onAccept: (SocketChannel) -> Unit,
) : ChannelHandler {
    private val server: ServerSocketChannel = ServerSocketChannel.open()

    init {
        server.setOption(StandardSocketOptions.SO_REUSEADDR, true)
        server.bind(InetSocketAddress(port), 256)
    }

    private val key: SelectionKey = loop.register(server, SelectionKey.OP_ACCEPT, this)

    override fun onReady(key: SelectionKey) {
        var accepted = 0
        while (accepted < MAX_ACCEPTS_PER_TICK) {
            val ch = try {
                server.accept()
            } catch (e: IOException) {
                pauseAccepting(e)
                return
            } ?: return
            accepted++
            onAccept(ch)
        }
    }

    private fun pauseAccepting(cause: IOException) {
        Log.warn("accept: $cause, приём подключений приостановлен на $PAUSE_MS мс")
        if (!key.isValid) return
        key.interestOps(0)
        loop.schedule(PAUSE_MS) {
            if (key.isValid) key.interestOps(SelectionKey.OP_ACCEPT)
        }
    }

    fun close() = closeQuietly(server)

    private companion object {
        const val MAX_ACCEPTS_PER_TICK = 64
        const val PAUSE_MS = 200L
    }
}
