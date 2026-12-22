package app.beatbridge.devices

import app.beatbridge.devices.openrgb.OpenRgbConnection
import app.beatbridge.devices.openrgb.OpenRgbDiscovery
import app.beatbridge.devices.openrgb.OpenRgbOutput
import app.beatbridge.devices.openrgb.OpenRgbProtocol
import app.beatbridge.devices.openrgb.resampleRgb
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

class OpenRgbTest {
    /** Encodes controller data the way OpenRGB's RGBController::GetDeviceDescription does, for protocol [v]. */
    private class Enc {
        val b = ByteArrayOutputStream()
        fun u16(v: Int) { b.write(v and 0xFF); b.write((v shr 8) and 0xFF) }
        fun i32(v: Int) { b.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun str(s: String) { val x = s.toByteArray(); u16(x.size + 1); b.write(x); b.write(0) }
    }

    private fun controller(v: Int, type: Int, name: String, modes: List<String>, zones: List<Pair<String, Int>>, matrix: Boolean = false): ByteArray {
        val e = Enc()
        e.i32(type); e.str(name)
        if (v >= 1) e.str("Vendor")
        e.str("Desc"); e.str("1.0"); e.str("SER1"); e.str("HID: /dev/$name")
        e.u16(modes.size); e.i32(0)
        for (m in modes) {
            e.str(m)
            if (v < 6) e.i32(7)
            e.i32(1); e.i32(0); e.i32(100)
            if (v >= 3) { e.i32(0); e.i32(100) }
            e.i32(0); e.i32(1); e.i32(50)
            if (v >= 3) e.i32(100)
            e.i32(0); e.i32(1)
            e.u16(1); e.i32(0x00FF00)
        }
        e.u16(zones.size)
        for ((i, z) in zones.withIndex()) {
            e.str(z.first); e.i32(1); e.i32(z.second); e.i32(z.second); e.i32(z.second)
            if (matrix && i == 0) {
                val h = 2; val w = 3
                e.u16(8 + 4 * h * w); e.i32(h); e.i32(w); repeat(h * w) { e.i32(it) }
            } else e.u16(0)
            if (v >= 4) { e.u16(1); e.str("seg"); e.i32(0); e.i32(0); e.i32(z.second) }
            if (v >= 5) e.i32(0)
        }
        val leds = zones.sumOf { it.second }
        e.u16(leds)
        repeat(leds) { e.str("Led $it"); if (v < 6) e.i32(it) }
        e.u16(leds); repeat(leds) { e.i32(0) }
        if (v >= 5) { e.u16(0); e.i32(0) }
        val body = e.b.toByteArray()
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(4 + body.size).array() + body
    }

    @Test fun headerAndUpdateLedsBytes() {
        val h = OpenRgbProtocol.header(2, OpenRgbProtocol.UPDATE_LEDS, 14)
        assertArrayEquals(byteArrayOf(0x4F, 0x52, 0x47, 0x42, 2, 0, 0, 0, 0x1A, 0x04, 0, 0, 14, 0, 0, 0), h)
        val p = OpenRgbProtocol.updateLeds(1, byteArrayOf(10, 20, 30, 40, 50, 60), 2)
        // header(dev 1, id 1050, size 14) + data_size 14 + num_colors 2 + R G B pad ×2
        val expected = byteArrayOf(0x4F, 0x52, 0x47, 0x42, 1, 0, 0, 0, 0x1A, 0x04, 0, 0, 14, 0, 0, 0,
            14, 0, 0, 0, 2, 0, 10, 20, 30, 0, 40, 50, 60, 0)
        assertArrayEquals(expected, p)
        assertEquals(expected.size, OpenRgbProtocol.updateLedsSize(2))
        assertArrayEquals(byteArrayOf(0x4F, 0x52, 0x47, 0x42, 0, 0, 0, 0, 50, 0, 0, 0, 11, 0, 0, 0) +
            "BeatBridge".toByteArray() + 0, OpenRgbProtocol.clientName("BeatBridge"))
        // protocol 0 asks for controller data without a version, 1+ with it
        assertEquals(16, OpenRgbProtocol.controllerDataRequest(3, 0).size)
        assertEquals(20, OpenRgbProtocol.controllerDataRequest(3, 5).size)
    }

    @Test fun parsesControllerDataAtEveryVersion() {
        for (v in 0..5) {
            val data = controller(v, 5, "K70 RGB", listOf("Direct", "Static", "Rainbow Wave"), listOf("Keyboard" to 104, "Logo" to 2), matrix = true)
            val c = assertNotNull("v$v", OpenRgbProtocol.parseController(data, v))!!
            assertEquals("K70 RGB", c.name)
            assertEquals(if (v >= 1) "Vendor" else "", c.vendor)
            assertEquals("Keyboard", c.typeName)
            assertEquals(106, c.leds)
            assertEquals(listOf("Keyboard", "Logo"), c.zones.map { it.name })
            assertEquals(listOf(104, 2), c.zones.map { it.leds })
            assertEquals(3, c.modes.size)
            assertTrue(c.hasDirect)
            assertEquals("HID: /dev/K70 RGB", c.location)
        }
    }

    @Test fun rejectsTruncatedData() {
        val data = controller(3, 1, "RAM", listOf("Direct"), listOf("Stick" to 8))
        assertNull(OpenRgbProtocol.parseController(data.copyOf(data.size / 2), 3))
        assertNull(OpenRgbProtocol.parseController(ByteArray(3), 3))
    }

    @Test fun resamples() {
        val src = byteArrayOf(0, 0, 0, 100, 100, 100, 200, 200, 200, 50, 50, 50)
        val one = ByteArray(3); resampleRgb(src, 4, one, 1)
        assertArrayEquals(byteArrayOf(87, 87, 87), one)
        val two = ByteArray(6); resampleRgb(src, 4, two, 2)
        assertArrayEquals(byteArrayOf(50, 50, 50, 125, 125, 125), two)
        val up = ByteArray(9); resampleRgb(byteArrayOf(0, 0, 0, 200.toByte(), 100, 0), 2, up, 3)
        assertArrayEquals(byteArrayOf(0, 0, 0, 100, 50, 0, 200.toByte(), 100, 0), up)
    }

    /** A tiny OpenRGB SDK server: answers the handshake and controller queries, records what it gets. */
    private inner class FakeServer(val version: Int, var controllers: List<Pair<String, Int>>, val dropAfterUpdates: Int = -1) {
        val server = ServerSocket(0)
        val port get() = server.localPort
        val names = CopyOnWriteArrayList<String>()
        val customModes = CopyOnWriteArrayList<Int>()
        val updates = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        val connections = CopyOnWriteArrayList<Socket>()
        @Volatile var sendListUpdateAfter = -1
        @Volatile var swapOnListUpdate = false

        init {
            Thread({
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    connections += s
                    Thread({ serve(s) }, "fake-orgb").apply { isDaemon = true; start() }
                }
            }, "fake-orgb-accept").apply { isDaemon = true; start() }
        }

        private fun reply(s: Socket, dev: Int, id: Int, data: ByteArray) {
            synchronized(s) { s.getOutputStream().write(OpenRgbProtocol.packet(dev, id, data)); s.getOutputStream().flush() }
        }

        private fun serve(s: Socket) {
            val input = DataInputStream(s.getInputStream())
            var updatesHere = 0
            try {
                while (true) {
                    val h = ByteArray(16); input.readFully(h)
                    val bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
                    bb.position(4)
                    val dev = bb.int; val id = bb.int; val size = bb.int
                    val data = ByteArray(size); input.readFully(data)
                    val d = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                    when (id) {
                        OpenRgbProtocol.REQUEST_PROTOCOL_VERSION -> if (version > 0) reply(s, 0, id, OpenRgbProtocol.u32(version))
                        OpenRgbProtocol.SET_CLIENT_NAME -> names += String(data, 0, data.size - 1)
                        OpenRgbProtocol.REQUEST_CONTROLLER_COUNT -> reply(s, 0, id, OpenRgbProtocol.u32(controllers.size))
                        OpenRgbProtocol.REQUEST_CONTROLLER_DATA -> {
                            val v = if (size >= 4) d.int else 0
                            val (n, leds) = controllers[dev]
                            reply(s, dev, id, controller(v, 5, n, listOf("Direct"), listOf("Zone" to leds)))
                        }
                        OpenRgbProtocol.SET_CUSTOM_MODE -> customModes += dev
                        OpenRgbProtocol.UPDATE_LEDS -> {
                            val dataSize = d.int; val count = d.short.toInt()
                            assertEquals(size, dataSize)
                            assertEquals(4 + 2 + 4 * count, dataSize)
                            val rgb = ByteArray(count * 3)
                            for (i in 0 until count) { rgb[i * 3] = d.get(); rgb[i * 3 + 1] = d.get(); rgb[i * 3 + 2] = d.get(); d.get() }
                            updates += dev to rgb
                            updatesHere++
                            if (updatesHere == sendListUpdateAfter) {
                                sendListUpdateAfter = -1
                                if (swapOnListUpdate) controllers = controllers.reversed()
                                reply(s, 0, OpenRgbProtocol.DEVICE_LIST_UPDATED, ByteArray(0))
                            }
                            if (dropAfterUpdates > 0 && updates.size == dropAfterUpdates) { s.close(); return }
                        }
                    }
                }
            } catch (_: Exception) { runCatching { s.close() } }
        }

        fun close() { server.close(); connections.forEach { runCatching { it.close() } } }
    }

    private fun waitFor(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    @Test fun discoversAndStreamsToAFakeServer() {
        val srv = FakeServer(3, listOf("Aura DRAM" to 8, "K70" to 4))
        try {
            val host = "127.0.0.1:${srv.port}"
            val found = OpenRgbDiscovery.scan(3000, listOf(host))
            assertEquals(listOf("Aura DRAM", "K70"), found.map { it.name })
            val k70 = found[1]
            assertEquals(DeviceKind.OPENRGB, k70.kind)
            assertEquals(host, k70.host)
            assertEquals(4, k70.leds)
            assertEquals("1", k70.props["index"])
            assertEquals("Keyboard", k70.props["type"])
            assertEquals("Zone:4", k70.props["zones"])
            assertEquals("1", k70.props["direct"])
            assertTrue(srv.names.contains("BeatBridge"))

            val out = OpenRgbOutput(host, k70.props)
            try {
                // 2-pixel canvas (red, blue) → 4 keyboard LEDs, interpolated.
                val rgb = byteArrayOf(255.toByte(), 0, 0, 0, 0, 255.toByte())
                assertTrue(waitFor { out.send(rgb, 2); srv.updates.isNotEmpty() })
                assertTrue(out.online)
                assertEquals("", out.status)
                assertEquals(listOf(1), srv.customModes.distinct())
                val (dev, colors) = srv.updates.last()
                assertEquals(1, dev)
                assertEquals(12, colors.size)
                assertEquals(255, colors[0].toInt() and 0xFF)
                assertEquals(255, colors[11].toInt() and 0xFF)
                // newest frame only, at most ~45 a second
                val t0 = System.currentTimeMillis(); val n0 = srv.updates.size
                while (System.currentTimeMillis() - t0 < 500) { out.send(rgb, 2) }
                val rate = (srv.updates.size - n0) * 2
                assertTrue("rate $rate", rate in 10..60)
            } finally { out.close() }
        } finally { srv.close() }
    }

    @Test fun reconnectsAfterTheServerDropsUs() {
        OpenRgbConnection.retryBaseMs = 100
        val srv = FakeServer(5, listOf("Strip" to 3), dropAfterUpdates = 2)
        try {
            val out = OpenRgbOutput("127.0.0.1:${srv.port}", mapOf("index" to "0", "leds" to "3", "name" to "Strip", "location" to "HID: /dev/Strip"))
            try {
                val rgb = ByteArray(9) { 77 }
                assertTrue(waitFor(8000) { out.send(rgb, 3); srv.updates.size >= 5 })
                assertTrue("reconnected", srv.connections.size >= 2)
                assertTrue("custom mode set again after reconnect", srv.customModes.size >= 2)
                assertTrue(waitFor { out.online })
            } finally { out.close() }
        } finally { srv.close(); OpenRgbConnection.retryBaseMs = 1000 }
    }

    @Test fun followsItsControllerWhenTheListChanges() {
        val srv = FakeServer(4, listOf("Fan hub" to 2, "Mouse" to 1))
        try {
            val out = OpenRgbOutput("127.0.0.1:${srv.port}", mapOf("index" to "1", "leds" to "1", "name" to "Mouse", "location" to "HID: /dev/Mouse"))
            try {
                srv.swapOnListUpdate = true
                srv.sendListUpdateAfter = 1
                val rgb = byteArrayOf(9, 9, 9)
                assertTrue(waitFor { out.send(rgb, 1); srv.updates.size >= 1 })
                assertEquals(1, srv.updates.first().first)
                // After DEVICE_LIST_UPDATED the mouse is controller 0.
                assertTrue(waitFor { out.send(rgb, 1); srv.updates.last().first == 0 })
                assertFalse(srv.updates.drop(srv.updates.indexOfFirst { it.first == 0 }).any { it.first == 1 })
            } finally { out.close() }
        } finally { srv.close() }
    }

    @Test fun talksToAProtocolZeroServer() {
        val srv = FakeServer(0, listOf("Old strip" to 5))
        try {
            val found = OpenRgbDiscovery.scan(3000, listOf("127.0.0.1:${srv.port}"))
            assertEquals(1, found.size)
            assertEquals(5, found[0].leds)
        } finally { srv.close() }
    }

    @Test fun reportsWhenOpenRgbIsNotRunning() {
        val free = ServerSocket(0).use { it.localPort }
        assertTrue(OpenRgbDiscovery.scan(800, listOf("127.0.0.1:$free")).isEmpty())
        val out = OpenRgbOutput("127.0.0.1:$free", mapOf("index" to "0", "leds" to "4"))
        try {
            assertTrue(waitFor { out.status.contains("OpenRGB") && !out.status.contains("Connecting") })
            assertFalse(out.online)
            out.send(ByteArray(12), 4)   // must not block or throw
        } finally { out.close() }
    }
}
