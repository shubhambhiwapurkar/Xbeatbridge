package app.beatbridge.devices.hue

import app.beatbridge.devices.DeviceKind
import org.bouncycastle.tls.TlsPSKIdentityManager
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DTLSServerProtocol
import org.bouncycastle.tls.DatagramTransport
import org.bouncycastle.tls.PSKTlsServer
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Collections

class HueTest {
    private val area = "1a8d99cc-967b-44f2-9202-43f976c0fa6b"

    @Test fun packetMatchesTheDocumentedLayout() {
        // The example from Hyperion's LedDevicePhilipsHue.cpp: channel 0 red, 1 green, 2 blue, 3 white.
        val p = HueStream.build(7, area, intArrayOf(0, 1, 2, 3), intArrayOf(
            0xFFFF, 0, 0, 0, 0xFFFF, 0, 0, 0, 0xFFFF, 0xFFFF, 0xFFFF, 0xFFFF,
        ))
        val expected = "HueStream".toByteArray().toList() + listOf<Byte>(2, 0, 7, 0, 0, 0, 0) + area.toByteArray().toList() +
            bytes(0x00, 0xff, 0xff, 0x00, 0x00, 0x00, 0x00) + bytes(0x01, 0x00, 0x00, 0xff, 0xff, 0x00, 0x00) +
            bytes(0x02, 0x00, 0x00, 0x00, 0x00, 0xff, 0xff) + bytes(0x03, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff)
        assertArrayEquals(expected.toByteArray(), p)
        assertEquals(16 + 36 + 7 * 4, p.size)
    }

    @Test fun packetCapsAtTwentyChannelsAndClamps() {
        val ids = IntArray(25) { it }
        val p = HueStream.build(0, area, ids, IntArray(75) { 70000 })
        assertEquals(HueStream.size(20), p.size)
        assertEquals(0xFF.toByte(), p[HueStream.HEADER_SIZE + HueStream.ID_SIZE + 1])
    }

    private fun bytes(vararg v: Int) = v.map { it.toByte() }

    @Test fun channelsAverageTheirSliceInLinearLight() {
        val mix = HueChannelMixer()
        // 4 pixels → 2 channels: [red, black] and [white, white].
        val rgb = byteArrayOf(-1, 0, 0, 0, 0, 0, -1, -1, -1, -1, -1, -1)
        val out = IntArray(6)
        mix.mix(rgb, 4, 2, out)
        // Half of full red in linear light is sRGB ~0.735, not 0.5.
        assertEquals(0.735f, out[0] / 65535f, 0.01f)
        assertEquals(0, out[1]); assertEquals(0, out[2])
        assertEquals(65535, out[3]); assertEquals(65535, out[5])
    }

    @Test fun fewerPixelsThanChannelsRepeatsPixels() {
        val mix = HueChannelMixer()
        val out = IntArray(9)
        mix.mix(byteArrayOf(-1, 0, 0), 1, 3, out)
        for (c in 0 until 3) assertEquals(65535, out[c * 3])
        val out2 = IntArray(9)
        mix.mix(byteArrayOf(0, 0, -1, 0, -1, 0), 2, 3, out2)
        assertEquals(65535, out2[2])          // channel 0 ← pixel 0 (blue)
        assertEquals(65535, out2[3 * 2 + 1])  // channel 2 ← pixel 1 (green)
    }

    @Test fun pairingResponses() {
        assertTrue(HuePairing.parsePairResponse("""[{"error":{"type":101,"address":"","description":"link button not pressed"}}]""")
            is HuePairing.PairResponse.LinkButton)
        val ok = HuePairing.parsePairResponse("""[{"success":{"username":"abcDEF123","clientkey":"0123456789ABCDEF0123456789ABCDEF"}}]""")
            as HuePairing.PairResponse.Ok
        assertEquals("abcDEF123", ok.username)
        assertEquals("0123456789ABCDEF0123456789ABCDEF", ok.clientkey)
        assertTrue(HuePairing.parsePairResponse("garbage") is HuePairing.PairResponse.Error)
    }

    private val areasJson = """{"errors":[],"data":[
        {"id":"$area","type":"entertainment_configuration","metadata":{"name":"Living room"},
         "configuration_type":"music","status":"inactive",
         "channels":[{"channel_id":0,"position":{"x":0.8,"y":0.1,"z":0}},
                     {"channel_id":1,"position":{"x":-0.9,"y":0.5,"z":0}},
                     {"channel_id":2,"position":{"x":0.0,"y":0.9,"z":0}}]},
        {"id":"short-id","type":"entertainment_configuration","channels":[]}]}"""

    @Test fun areasOrderChannelsLeftToRight() {
        val areas = HuePairing.parseAreas(areasJson)
        assertEquals(1, areas.size)
        val a = areas[0]
        assertEquals("Living room", a.name)
        assertEquals("music", a.type)
        assertArrayEquals(intArrayOf(1, 2, 0), a.channelIds)
        assertEquals(mapOf("area" to area, "areaName" to "Living room", "channels" to "3", "channelIds" to "1,2,0"), HuePairing.areaProps(a))
    }

    @Test fun discoveryParsing() {
        val found = HueDiscovery.parseCloud("""[{"id":"001788fffe6a1b2c","internalipaddress":"192.168.1.20","port":443}]""")
        assertEquals(1, found.size)
        assertEquals(DeviceKind.HUE, found[0].kind)
        assertEquals("192.168.1.20", found[0].host)
        assertEquals("true", found[0].props[HueDiscovery.P_NEEDS_PAIRING])
        assertEquals("Hue bridge 6A1B2C", found[0].name)
        val m = HueDiscovery.fromMdns("Hue Bridge - 6A1B2C", "192.168.1.20", 443, mapOf("bridgeid" to "001788fffe6a1b2c"))
        assertEquals("001788fffe6a1b2c", m.props[HuePairing.P_BRIDGE_ID])
        assertTrue(HueDiscovery.parseCloud("not json").isEmpty())
    }

    /** A fake bridge: answers the REST calls and records them. */
    private class FakeBridge(private val pressed: () -> Boolean = { true }) : HueHttp {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var status = "active"
        override fun request(method: String, path: String, body: String?, headers: Map<String, String>): HueResponse {
            calls += "$method $path ${body ?: ""}".trim()
            return when {
                method == "POST" && path == "/api" -> HueResponse(200,
                    if (pressed()) """[{"success":{"username":"user1","clientkey":"00112233445566778899aabbccddeeff"}}]"""
                    else """[{"error":{"type":101,"description":"link button not pressed"}}]""", emptyMap())
                path == "/auth/v1" -> HueResponse(200, "", mapOf("hue-application-id" to listOf("app-id-1")))
                method == "GET" && path.endsWith("entertainment_configuration") -> HueResponse(200,
                    """{"errors":[],"data":[{"id":"1a8d99cc-967b-44f2-9202-43f976c0fa6b","metadata":{"name":"Living room"},"configuration_type":"music",
                    "channels":[{"channel_id":0,"position":{"x":-1,"y":0,"z":0}},{"channel_id":1,"position":{"x":1,"y":0,"z":0}}]}]}""", emptyMap())
                method == "GET" -> HueResponse(200, """{"errors":[],"data":[{"status":"$status"}]}""", emptyMap())
                else -> HueResponse(200, """{"errors":[],"data":[]}""", emptyMap())
            }
        }
    }

    @Test fun pairingFlow() {
        var pressed = false
        val bridge = FakeBridge { pressed }
        assertTrue(HuePairing.pair(bridge, "Phone", emptyMap()) { "fp" } is HuePairResult.NeedsLinkButton)
        pressed = true
        val r = HuePairing.pair(bridge, "My Phone!", emptyMap()) { "fp" } as HuePairResult.Paired
        assertEquals(null, r.message)
        assertEquals("user1", r.props[HuePairing.P_USERNAME])
        assertEquals("app-id-1", r.props[HuePairing.P_APP_ID])
        assertEquals("fp", r.props[HuePairing.P_CERT])
        assertEquals("0,1", r.props[HuePairing.P_CHANNEL_IDS])
        assertTrue(bridge.calls.any { it.contains("\"devicetype\":\"beatbridge#My Phone\"") && it.contains("\"generateclientkey\":true") })
    }

    @Test fun outputWithoutPairingSaysSo() {
        val o = HueOutput("10.0.0.1", emptyMap())
        assertTrue(o.status.contains("Pair"))
        o.send(ByteArray(3), 1)   // must not throw or block
        o.close()
    }

    /** End to end against a local DTLS PSK server: start, handshake, stream, stop. */
    @Test fun streamsOverDtlsAndStopsOnClose() {
        val key = "00112233445566778899aabbccddeeff"
        val serverSocket = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val received = Collections.synchronizedList(ArrayList<ByteArray>())
        val server = Thread {
            val crypto = BcTlsCrypto(SecureRandom())
            val ids = object : TlsPSKIdentityManager {
                override fun getHint(): ByteArray? = null
                override fun getPSK(identity: ByteArray): ByteArray? = if (String(identity) == "app-id-1") HueDtls.hex(key) else null
            }
            val s = object : PSKTlsServer(crypto, ids) {
                override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.DTLSv12.only()
                override fun getSupportedCipherSuites(): IntArray = intArrayOf(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256)
            }
            runCatching {
                val t = DTLSServerProtocol().accept(s, LearningTransport(serverSocket))
                val buf = ByteArray(1500)
                while (received.size < 10) {
                    val n = t.receive(buf, 0, buf.size, 3000)
                    if (n > 0) received += buf.copyOf(n)
                }
                t.close()
            }
        }.apply { isDaemon = true; start() }

        val bridge = FakeBridge()
        val props = mapOf("username" to "user1", "clientkey" to key, "appId" to "app-id-1", "area" to area, "channelIds" to "4,7")
        val out = HueOutput("127.0.0.1", props, bridge, serverSocket.localPort, 50)
        val rgb = byteArrayOf(-1, 0, 0, 0, 0, -1)   // red, blue
        val deadline = System.currentTimeMillis() + 10_000
        while (received.size < 10 && System.currentTimeMillis() < deadline) { out.send(rgb, 2); Thread.sleep(10) }
        assertTrue("received ${received.size}, status ${out.status}", received.size >= 10)
        assertTrue(out.online)
        val last = received.last()
        assertEquals("HueStream", String(last, 0, 9))
        assertEquals(area, String(last, 16, 36))
        val ch = 52
        assertEquals(4, last[ch].toInt())
        assertEquals(0xFF.toByte(), last[ch + 1]); assertEquals(0.toByte(), last[ch + 5])     // channel 4 = red
        assertEquals(7, last[ch + 7].toInt())
        assertEquals(0xFF.toByte(), last[ch + 7 + 5])                                         // channel 7 = blue
        out.close()
        server.join(3000)
        val stopDeadline = System.currentTimeMillis() + 3000
        while (bridge.calls.none { it.contains("\"stop\"") } && System.currentTimeMillis() < stopDeadline) Thread.sleep(20)
        assertTrue(bridge.calls.first { it.startsWith("PUT") }.contains("\"start\""))
        assertTrue(bridge.calls.any { it.startsWith("PUT") && it.contains("\"stop\"") })
        serverSocket.close()
    }

    /** Server side of a UDP "connection": replies to whoever sent the first datagram. */
    private class LearningTransport(private val s: DatagramSocket) : DatagramTransport {
        @Volatile private var peer: SocketAddress? = null
        override fun getReceiveLimit() = 1500
        override fun getSendLimit() = 1400
        override fun receive(buf: ByteArray, off: Int, len: Int, waitMillis: Int): Int {
            s.soTimeout = waitMillis.coerceAtLeast(1)
            val p = DatagramPacket(buf, off, len)
            return try { s.receive(p); peer = p.socketAddress; p.length } catch (e: SocketTimeoutException) { -1 }
        }
        override fun send(buf: ByteArray, off: Int, len: Int) { peer?.let { s.send(DatagramPacket(buf, off, len, it)) } }
        override fun close() {}
    }
}
