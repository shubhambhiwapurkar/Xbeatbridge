package app.beatbridge.devices.openrgb

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** "host" or "host:port" → host and port (default [OpenRgbProtocol.PORT]). */
internal fun splitHostPort(hostPort: String): Pair<String, Int> {
    val s = hostPort.trim()
    val i = s.lastIndexOf(':')
    if (i > 0 && s.indexOf(':') == i) {
        val port = s.substring(i + 1).toIntOrNull()
        if (port != null && port in 1..65535) return s.substring(0, i) to port
    }
    return s to OpenRgbProtocol.PORT
}

/**
 * One TCP session with an OpenRGB SDK server. Blocking: used by [OpenRgbDiscovery] and by the
 * connection thread behind [OpenRgbOutput], never on the show thread.
 */
internal class OpenRgbSession(host: String, port: Int, connectTimeoutMs: Int) : Closeable {
    class Packet(val devId: Int, val id: Int, val data: ByteArray)

    private val socket = Socket()
    private val input: DataInputStream
    private val output: BufferedOutputStream
    /** Protocol version both sides speak, set by [handshake]. */
    var version = 0
        private set

    init {
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            input = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
            output = BufferedOutputStream(socket.getOutputStream(), 65536)
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
    }

    /**
     * Negotiates the protocol version (a server on protocol 0 never answers: after
     * [replyTimeoutMs] we assume 0) and tells the server our name.
     */
    fun handshake(clientName: String, replyTimeoutMs: Int) {
        write(OpenRgbProtocol.protocolVersionRequest())
        flush()
        version = 0
        val deadline = System.currentTimeMillis() + replyTimeoutMs
        try {
            while (true) {
                val left = (deadline - System.currentTimeMillis()).toInt()
                if (left <= 0) break
                socket.soTimeout = left
                val p = read()
                if (p.id == OpenRgbProtocol.REQUEST_PROTOCOL_VERSION && p.data.size >= 4) {
                    version = minOf(le32(p.data, 0), OpenRgbProtocol.MAX_VERSION).coerceAtLeast(0)
                    break
                }
            }
        } catch (_: SocketTimeoutException) { /* protocol 0 */ }
        write(OpenRgbProtocol.clientName(clientName))
        flush()
    }

    /** The server's controllers in list order (null where one could not be parsed). */
    fun controllers(replyTimeoutMs: Int): List<OpenRgbProtocol.Controller?> {
        socket.soTimeout = replyTimeoutMs
        write(OpenRgbProtocol.packet(0, OpenRgbProtocol.REQUEST_CONTROLLER_COUNT)); flush()
        val count = await(OpenRgbProtocol.REQUEST_CONTROLLER_COUNT, -1).let { if (it.data.size >= 4) le32(it.data, 0) else 0 }
        val list = ArrayList<OpenRgbProtocol.Controller?>()
        for (i in 0 until count.coerceIn(0, 512)) {
            write(OpenRgbProtocol.controllerDataRequest(i, version)); flush()
            val p = await(OpenRgbProtocol.REQUEST_CONTROLLER_DATA, i)
            list += OpenRgbProtocol.parseController(p.data, version)
        }
        return list
    }

    /** Packets that arrived unasked (e.g. DEVICE_LIST_UPDATED) while we waited for a reply. */
    val unsolicited = ArrayList<Int>()

    private fun await(id: Int, devId: Int): Packet {
        while (true) {
            val p = read()
            if (p.id == id && (devId < 0 || p.devId == devId)) return p
            unsolicited += p.id
        }
    }

    fun read(): Packet {
        val h = ByteArray(OpenRgbProtocol.HEADER_SIZE)
        input.readFully(h)
        if (h[0] != 'O'.code.toByte() || h[1] != 'R'.code.toByte() || h[2] != 'G'.code.toByte() || h[3] != 'B'.code.toByte()) {
            throw IOException("not an OpenRGB server")
        }
        val size = le32(h, 12)
        if (size < 0 || size > 16 shl 20) throw IOException("bad OpenRGB packet size $size")
        val data = ByteArray(size)
        input.readFully(data)
        return Packet(le32(h, 4), le32(h, 8), data)
    }

    /** Reads every packet already buffered, without blocking. Returns their ids. */
    fun drain(): List<Int> {
        val ids = ArrayList<Int>(unsolicited)
        unsolicited.clear()
        while (input.available() >= OpenRgbProtocol.HEADER_SIZE) ids += read().id
        return ids
    }

    fun write(b: ByteArray, len: Int = b.size) = output.write(b, 0, len)
    fun flush() = output.flush()

    override fun close() { runCatching { socket.close() } }

    companion object {
        fun le32(b: ByteArray, p: Int): Int =
            (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or
                ((b[p + 2].toInt() and 0xFF) shl 16) or ((b[p + 3].toInt() and 0xFF) shl 24)
    }
}
