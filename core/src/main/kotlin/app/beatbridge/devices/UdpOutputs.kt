package app.beatbridge.devices

import app.beatbridge.WledProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID

/** Opens a UDP socket to [host] (an IP or a name); the address is looked up once per connection. */
abstract class UdpOutput(name: String, maxFps: Int, keepAliveMs: Long = 0) : WorkerOutput(name, maxFps, keepAliveMs) {
    protected var socket: DatagramSocket? = null
    protected lateinit var address: InetAddress

    protected fun openUdp(host: String, broadcast: Boolean = false) {
        address = runCatching { InetAddress.getByName(host.trim()) }.getOrElse { throw IllegalStateException("Can't find \"$host\" on the network") }
        socket = DatagramSocket().apply { if (broadcast || host.endsWith(".255")) this.broadcast = true }
    }

    protected fun udp(p: ByteArray, port: Int, to: InetAddress = address) {
        socket?.send(DatagramPacket(p, p.size, to, port))
    }

    override fun shutdown() { socket?.close(); socket = null }
}

/**
 * WLED over DDP (3waylabs.com/ddp, as WLED implements it in wled00/udp.cpp): every frame as RGB,
 * split into 480-pixel packets with PUSH on the last. WLED leaves realtime mode 2.5 s after the
 * last packet, so a keep-alive frame goes out every second when the show is quiet.
 */
class WledDdpOutput(private val host: String) : UdpOutput("ddp", 120, keepAliveMs = 1000) {
    private var seq = 1
    private var last = ByteArray(0)
    private var lastPixels = 0

    override fun open() { openUdp(host) }

    override fun write(rgb: ByteArray, pixels: Int) {
        for (p in WledProtocol.ddpPackets(rgb, pixels, seq)) udp(p, WledProtocol.DDP_PORT)
        seq = if (seq >= 15) 1 else seq + 1
        if (last.size != rgb.size) last = ByteArray(rgb.size)
        System.arraycopy(rgb, 0, last, 0, rgb.size); lastPixels = pixels
    }

    override fun keepAlive() { if (lastPixels > 0) write(last.copyOf(), lastPixels) }
}

/**
 * Art-Net (ArtDmx) to any node: 170 RGB pixels per universe (510 channels), consecutive universes
 * from props["universe"] (default 0). Sent at up to 44 fps, the DMX512 refresh rate.
 * Props: universe, perUniverse (pixels per universe, default 170).
 */
class ArtNetOutput(private val host: String, props: Map<String, String>) : UdpOutput("artnet", 44, keepAliveMs = 1000) {
    private val universe = props["universe"]?.toIntOrNull()?.coerceIn(0, 32767) ?: 0
    private val perUniverse = props["perUniverse"]?.toIntOrNull()?.coerceIn(1, 170) ?: 170
    private var seq = 1
    private var last: ByteArray? = null
    private var lastPixels = 0

    override fun open() { openUdp(host) }

    override fun write(rgb: ByteArray, pixels: Int) {
        var px = 0; var u = universe
        while (px < pixels) {
            val n = minOf(perUniverse, pixels - px)
            udp(Protocols.artDmx(u, seq, rgb, px * 3, n * 3), Protocols.ARTNET_PORT)
            px += n; u++
        }
        seq = if (seq >= 255) 1 else seq + 1
        last = rgb.copyOf(); lastPixels = pixels
    }

    override fun keepAlive() { last?.let { write(it, lastPixels) } }
}

/**
 * sACN / E1.31: 170 RGB pixels per universe from props["universe"] (default 1). Sends to the
 * universe's multicast group when host is "multicast" (or a 239.x address), else unicast.
 * E1.31 §6.6.1: receivers time out after 2.5 s, so the last frame repeats every second.
 */
class SacnOutput(private val host: String, props: Map<String, String>) : UdpOutput("sacn", 44, keepAliveMs = 1000) {
    private val universe = props["universe"]?.toIntOrNull()?.coerceIn(1, 63999) ?: 1
    private val perUniverse = props["perUniverse"]?.toIntOrNull()?.coerceIn(1, 170) ?: 170
    private val multicast = host.equals("multicast", true) || host.startsWith("239.")
    private val cid = UUID.nameUUIDFromBytes("beatbridge:$host:$universe".toByteArray()).let { u ->
        java.nio.ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
    }
    private val seqs = HashMap<Int, Int>()
    private var last: ByteArray? = null
    private var lastPixels = 0

    override fun open() {
        if (multicast) { socket = java.net.MulticastSocket().apply { timeToLive = 4 } } else openUdp(host)
    }

    override fun write(rgb: ByteArray, pixels: Int) {
        var px = 0; var u = universe
        while (px < pixels) {
            val n = minOf(perUniverse, pixels - px)
            val s = (seqs[u] ?: 0) + 1 and 0xFF
            seqs[u] = s
            val p = Protocols.e131(u, s, cid, "BeatBridge", rgb, px * 3, n * 3)
            udp(p, Protocols.SACN_PORT, if (multicast) InetAddress.getByName(Protocols.sacnMulticast(u)) else address)
            px += n; u++
        }
        last = rgb.copyOf(); lastPixels = pixels
    }

    override fun keepAlive() { last?.let { write(it, lastPixels) } }
}

/** Art-Net nodes answer an ArtPoll broadcast with their name. */
object ArtNetDiscovery {
    fun scan(timeoutMs: Int): List<FoundDevice> {
        val found = LinkedHashMap<String, FoundDevice>()
        runCatching {
            // Nodes answer to port 6454 of the poller (Art-Net 4, ArtPollReply), so listen there if we can.
            val sock = runCatching { DatagramSocket(null).apply { reuseAddress = true; bind(java.net.InetSocketAddress(Protocols.ARTNET_PORT)) } }
                .getOrElse { DatagramSocket() }
            sock.use { s ->
                s.broadcast = true
                s.soTimeout = 200
                val poll = Protocols.artPoll()
                s.send(DatagramPacket(poll, poll.size, InetAddress.getByName("255.255.255.255"), Protocols.ARTNET_PORT))
                val buf = ByteArray(1024)
                val end = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < end) {
                    val pk = DatagramPacket(buf, buf.size)
                    try { s.receive(pk) } catch (e: java.net.SocketTimeoutException) { continue }
                    val (name, ip) = Protocols.parseArtPollReply(buf, pk.length) ?: continue
                    val host = pk.address.hostAddress ?: ip
                    found.getOrPut(host) { FoundDevice(DeviceKind.ARTNET, name, host, 170, mapOf("universe" to "0")) }
                }
            }
        }
        return found.values.toList()
    }
}
