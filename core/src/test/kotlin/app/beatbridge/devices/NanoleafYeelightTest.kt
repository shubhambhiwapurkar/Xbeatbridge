package app.beatbridge.devices

import app.beatbridge.devices.nanoleaf.NanoleafDiscovery
import app.beatbridge.devices.nanoleaf.NanoleafOutput
import app.beatbridge.devices.nanoleaf.NanoleafPairing
import app.beatbridge.devices.nanoleaf.NanoleafProtocol
import app.beatbridge.devices.yeelight.YeelightDiscovery
import app.beatbridge.devices.yeelight.YeelightOutput
import app.beatbridge.devices.yeelight.YeelightProtocol
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class NanoleafYeelightTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun <T : Any> nn(x: T?, msg: String = "expected a value"): T { assertNotNull(msg, x); return x!! }

    // ---------------------------------------------------------------- Nanoleaf

    @Test fun nanoleafV2Packet() {
        val out = ByteArray(64)
        val n = NanoleafProtocol.packetV2(intArrayOf(0x0102, 5), bytes(255, 0, 128, 1, 2, 3), 0, out)
        assertEquals(18, n)
        assertArrayEquals(bytes(0, 2, 1, 2, 255, 0, 128, 0, 0, 0, 0, 5, 1, 2, 3, 0, 0, 0), out.copyOf(n))
        val t = ByteArray(10)
        assertEquals(10, NanoleafProtocol.packetV2(intArrayOf(7), bytes(9, 8, 7), 3, t))
        assertArrayEquals(bytes(0, 1, 0, 7, 9, 8, 7, 0, 0, 3), t)
    }

    @Test fun nanoleafV1Packet() {
        val p = ByteArray(15)
        assertEquals(15, NanoleafProtocol.packetV1(intArrayOf(33, 200), bytes(10, 20, 30, 40, 50, 60), 0, p))
        assertArrayEquals(bytes(2, 33, 1, 10, 20, 30, 0, 0, 200, 1, 40, 50, 60, 0, 0), p)
    }

    @Test fun nanoleafLayoutOrder() {
        // A row of panels plus a controller (id 0) and a Shapes controller (shapeType 12).
        val row = """{"numPanels":5,"sideLength":150,"positionData":[
            {"panelId":11,"x":300,"y":10,"o":0,"shapeType":2},
            {"panelId":0,"x":0,"y":0,"o":0,"shapeType":3},
            {"panelId":12,"x":0,"y":0,"o":0,"shapeType":2},
            {"panelId":13,"x":150,"y":5,"o":0,"shapeType":2},
            {"panelId":14,"x":450,"y":0,"o":0,"shapeType":2},
            {"panelId":99,"x":220,"y":0,"o":0,"shapeType":12}]}"""
        assertArrayEquals(intArrayOf(12, 13, 11, 14), NanoleafProtocol.orderPanels(NanoleafProtocol.parseLayout(row)))
        // Upright: bottom → top.
        val col = """{"positionData":[{"panelId":1,"x":0,"y":300,"shapeType":7},{"panelId":2,"x":5,"y":0,"shapeType":7},{"panelId":3,"x":0,"y":150,"shapeType":7}]}"""
        assertArrayEquals(intArrayOf(2, 3, 1), NanoleafProtocol.orderPanels(NanoleafProtocol.parseLayout(col)))
        // A ring of six hexagons: clockwise from the left (y up).
        val ring = """{"positionData":[
            {"panelId":1,"x":-100,"y":0,"shapeType":7},{"panelId":2,"x":-50,"y":87,"shapeType":7},
            {"panelId":3,"x":50,"y":87,"shapeType":7},{"panelId":4,"x":100,"y":0,"shapeType":7},
            {"panelId":5,"x":50,"y":-87,"shapeType":7},{"panelId":6,"x":-50,"y":-87,"shapeType":7}]}"""
        assertArrayEquals(intArrayOf(1, 2, 3, 4, 5, 6), NanoleafProtocol.orderPanels(NanoleafProtocol.parseLayout(ring)))
    }

    @Test fun nanoleafPairingParsing() {
        assertEquals("abc123", NanoleafPairing.parseToken("""{"auth_token":"abc123"}"""))
        assertNull(NanoleafPairing.parseToken("""{"nope":1}"""))
        val info = """{"name":"Shapes 5A1B","model":"NL42","firmwareVersion":"9.2.4",
            "panelLayout":{"layout":{"numPanels":3,"positionData":[
              {"panelId":40,"x":200,"y":0,"o":0,"shapeType":7},{"panelId":41,"x":0,"y":0,"o":0,"shapeType":7},
              {"panelId":0,"x":100,"y":0,"o":0,"shapeType":12}]}}}"""
        val r = NanoleafPairing.fromInfo(info, "tok", 16021) as NanoleafPairing.Result.Success
        assertEquals("tok", r.props["token"])
        assertEquals("41,40", r.props["panels"])
        assertEquals("v2", r.props["proto"])
        assertEquals("NL42", r.props["model"])
        assertEquals(2, r.panelCount)
        assertEquals("Shapes 5A1B", r.name)
        // Light Panels use the v1 stream; layout-less Essentials fall back to LED indices.
        val lp = NanoleafPairing.fromInfo("""{"model":"NL22","panelLayout":{"layout":{"positionData":[{"panelId":5,"x":0,"y":0,"shapeType":0}]}}}""", "t", 16021)
        assertEquals("v1", (lp as NanoleafPairing.Result.Success).props["proto"])
        val ess = NanoleafPairing.fromInfo("""{"model":"NL68"}""", "t", 16021) { """{"numLEDs":3}""" }
        assertEquals("0,1,2", (ess as NanoleafPairing.Result.Success).props["panels"])
    }

    @Test fun nanoleafSlicesAverageInLinearLight() {
        val out = ByteArray(6)
        // 4 pixels → 2 panels: red+green, blue+blue.
        NanoleafProtocol.slices(bytes(255, 0, 0, 0, 255, 0, 0, 0, 255, 0, 0, 255), 4, 2, out)
        val y = out[0].toInt() and 0xFF
        assertTrue("linear-light mix of red and green is bright yellow: $y", y in 180..192)
        assertEquals(y, out[1].toInt() and 0xFF)
        assertEquals(255, out[5].toInt() and 0xFF)
        // More panels than pixels: each panel takes the nearest pixel.
        val many = ByteArray(9)
        NanoleafProtocol.slices(bytes(10, 20, 30), 1, 3, many)
        assertArrayEquals(bytes(10, 20, 30, 10, 20, 30, 10, 20, 30), many)
    }

    @Test fun nanoleafDiscoveryParsing() {
        val ssdp = "HTTP/1.1 200 OK\r\nCache-Control: max-age=60\r\nST: nanoleaf:nl29\r\nUSN: uuid:1234\r\n" +
            "Location: http://192.168.1.50:16021\r\nnl-deviceid: AB:CD\r\nnl-devicename: Canvas 1F2E\r\n\r\n"
        val d = nn(NanoleafDiscovery.parseSsdp(ssdp, "192.168.1.50"))
        assertEquals(DeviceKind.NANOLEAF, d.kind)
        assertEquals("192.168.1.50", d.host)
        assertEquals("Canvas 1F2E", d.name)
        assertEquals("NL29", d.props["model"]); assertEquals("v2", d.props["proto"]); assertEquals("16021", d.props["port"])
        assertNull(NanoleafDiscovery.parseSsdp("HTTP/1.1 200 OK\r\nST: upnp:rootdevice\r\nLocation: http://1.2.3.4:80/\r\n", "1.2.3.4"))
        val m = NanoleafDiscovery.fromMdns("Shapes 5A1B", "10.0.0.9", 16021, mapOf("id" to "X", "md" to "NL22"))
        assertEquals("v1", m.props["proto"]); assertEquals("10.0.0.9", m.host)
    }

    /** A fake Nanoleaf: HTTP API on localhost, v1 so it can name the UDP port it listens on. */
    @Test fun nanoleafStreamsToFakeDevice() {
        val udp = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).apply { soTimeout = 3000 }
        var putBody = ""
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        http.createContext("/api/v1/tok/effects") { ex ->
            putBody = ex.requestBody.readBytes().decodeToString()
            val reply = """{"streamControlIpAddr":"127.0.0.1","streamControlPort":${udp.localPort},"streamControlProtocol":"udp"}""".toByteArray()
            ex.sendResponseHeaders(200, reply.size.toLong()); ex.responseBody.use { it.write(reply) }
        }
        http.start()
        val out = NanoleafOutput("127.0.0.1", mapOf("token" to "tok", "port" to http.address.port.toString(), "panels" to "7,8", "proto" to "v1"))
        try {
            out.send(bytes(255, 0, 0, 0, 0, 255), 2)
            val buf = ByteArray(64)
            var got: ByteArray? = null
            val end = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                udp.receive(p)
                val b = buf.copyOf(p.length)
                if (b.size == 15 && b[3] == 255.toByte()) { got = b; break }
                out.send(bytes(255, 0, 0, 0, 0, 255), 2)
            }
            assertArrayEquals(bytes(2, 7, 1, 255, 0, 0, 0, 0, 8, 1, 0, 0, 255, 0, 0), got)
            assertTrue(putBody.contains("\"extControlVersion\":\"v1\""))
            assertTrue(out.online)
            assertEquals("", out.status)
        } finally { out.close(); http.stop(0); udp.close() }
    }

    // ---------------------------------------------------------------- Yeelight

    @Test fun yeelightSearchReply() {
        // The example answer from the Yeelight Inter-Operation Specification.
        val reply = "HTTP/1.1 200 OK\r\nCache-Control: max-age=3600\r\nDate: \r\nExt: \r\n" +
            "Location: yeelight://192.168.1.239:55443\r\nServer: POSIX UPnP/1.0 YGLC/1\r\nid: 0x000000000015243f\r\n" +
            "model: color\r\nfw_ver: 18\r\nsupport: get_prop set_default set_power toggle set_bright start_cf stop_cf set_scene " +
            "cron_add cron_get cron_del set_ct_abx set_rgb\r\npower: on\r\nbright: 100\r\ncolor_mode: 2\r\nct: 4000\r\n" +
            "rgb: 16711680\r\nhue: 100\r\nsat: 35\r\nname: my_bulb\r\n"
        val b = nn(YeelightProtocol.parseSearchReply(reply))
        assertEquals("192.168.1.239", b.host); assertEquals(55443, b.port)
        assertEquals("0x000000000015243f", b.id); assertEquals("color", b.model)
        assertTrue("set_rgb" in b.support && "set_scene" in b.support)
        assertTrue(b.power)
        val f = YeelightDiscovery.toFound(b)
        assertEquals(DeviceKind.YEELIGHT, f.kind); assertEquals("my_bulb", f.name)
        assertEquals("55443", f.props["port"]); assertTrue(f.props["support"]!!.contains("set_bright"))
        assertNull(YeelightProtocol.parseSearchReply("HTTP/1.1 200 OK\r\nLocation: http://x\r\n"))
    }

    @Test fun yeelightCommands() {
        assertEquals("{\"id\":1,\"method\":\"set_rgb\",\"params\":[16711680,\"sudden\",0]}\r\n",
            YeelightProtocol.command(1, "set_rgb", 0xFF0000, "sudden", 0))
        assertEquals("{\"id\":7,\"method\":\"set_music\",\"params\":[1,\"192.168.1.2\",54321]}\r\n",
            YeelightProtocol.command(7, "set_music", 1, "192.168.1.2", 54321))
        assertEquals(0xFF0000 to 100, YeelightProtocol.split(255, 0, 0))
        assertEquals(1 to 1, YeelightProtocol.split(0, 0, 0))
        val (rgb, br) = YeelightProtocol.split(64, 32, 0)
        assertEquals(0xFF8000, rgb)
        assertTrue("dim orange → low brightness: $br", br in 3..7)
    }

    /** A fake bulb: takes the control connection, dials back on set_music, records what arrives. */
    private class FakeBulb {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val control = LinkedBlockingQueue<String>()
        val music = LinkedBlockingQueue<String>()
        @Volatile var dialBack = true
        private val t = Thread {
            runCatching {
                while (true) {
                    val c = server.accept()
                    Thread {
                        runCatching {
                            c.getInputStream().bufferedReader().forEachLine { line ->
                                control += line
                                c.getOutputStream().write("{\"id\":1,\"result\":[\"ok\"]}\r\n".toByteArray())
                                if (dialBack && line.contains("\"set_music\"") && line.contains("[1,")) {
                                    val m = Regex("""\[1,"([^"]+)",(\d+)]""").find(line)!!
                                    val s = Socket(m.groupValues[1], m.groupValues[2].toInt())
                                    Thread { runCatching { s.getInputStream().bufferedReader().forEachLine { music += it } } }.apply { isDaemon = true; start() }
                                }
                            }
                        }
                    }.apply { isDaemon = true; start() }
                }
            }
        }.apply { isDaemon = true; start() }
        fun close() = server.close()
    }

    private fun waitFor(q: LinkedBlockingQueue<String>, ms: Long, ok: (String) -> Boolean): String? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val s = q.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (ok(s)) return s
        }
        return null
    }

    @Test fun yeelightStreamsInMusicMode() {
        val bulb = FakeBulb()
        val out = YeelightOutput("127.0.0.1", mapOf("port" to bulb.server.localPort.toString(),
            "support" to "get_prop set_power set_bright set_rgb set_scene set_music"))
        try {
            val red = bytes(255, 0, 0, 255, 0, 0)
            val sender = Thread { repeat(80) { out.send(red, 2); Thread.sleep(25) } }.apply { start() }
            assertNotNull("switches the light on", waitFor(bulb.control, 3000) { it.contains("\"set_power\"") })
            assertNotNull("asks for music mode", waitFor(bulb.control, 3000) { it.contains("\"set_music\"") })
            assertNotNull("streams red over the music connection", waitFor(bulb.music, 3000) { it.contains("\"set_rgb\",\"params\":[16711680") })
            assertTrue(out.musicMode && out.online)
            sender.join()
        } finally { out.close(); bulb.close() }
    }

    @Test fun yeelightFallsBackWithoutMusicMode() {
        val bulb = FakeBulb().apply { dialBack = false }
        val out = YeelightOutput("127.0.0.1", mapOf("port" to bulb.server.localPort.toString(),
            "support" to "set_power set_bright set_rgb set_scene set_music"))
        try {
            out.send(bytes(0, 0, 255), 1)
            assertNotNull("one set_scene per update on the control connection",
                waitFor(bulb.control, 8000) { it.contains("\"set_scene\",\"params\":[\"color\",255,100]") })
            assertTrue(!out.musicMode && out.online)
        } finally { out.close(); bulb.close() }
    }

    @Test fun neverBlocksWhenTheDeviceIsAway() {
        // Nothing listens on these: send() must still return at once.
        val y = YeelightOutput("127.0.0.1", mapOf("port" to "1"))
        val n = NanoleafOutput("127.0.0.1", mapOf("token" to "t", "port" to "1", "panels" to "1,2,3"))
        val t0 = System.nanoTime()
        repeat(1000) { y.send(ByteArray(300), 100); n.send(ByteArray(300), 100) }
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500)
        y.close(); n.close()
        assertTrue(NanoleafOutput("h", emptyMap()).status.startsWith("Not paired"))
    }
}
