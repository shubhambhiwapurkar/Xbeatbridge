package app.beatbridge

import app.beatbridge.devices.ArtNetOutput
import app.beatbridge.devices.CanvasRole
import app.beatbridge.devices.DeviceKind
import app.beatbridge.devices.Discovery
import app.beatbridge.devices.FoundDevice
import app.beatbridge.devices.GoveeOutput
import app.beatbridge.devices.LifxOutput
import app.beatbridge.devices.LightOutput
import app.beatbridge.devices.OutputManager
import app.beatbridge.devices.Protocols
import app.beatbridge.devices.Resampler
import app.beatbridge.devices.SacnOutput
import app.beatbridge.devices.Slice
import app.beatbridge.devices.Swarm
import app.beatbridge.devices.WledDdpOutput
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class SwarmTest {
    private fun hex(s: String) = s.split(' ').filter { it.isNotBlank() }.map { it.toInt(16).toByte() }.toByteArray()

    // ---- packets -------------------------------------------------------------------------------

    @Test fun goveeDreamViewMatchesLedFx() {
        // The stream on/off payloads LedFx sends are BB 00 01 B1 0x 0y with an XOR checksum.
        assertArrayEquals(hex("BB 00 01 B1 01 0A"), Base64.getDecoder().decode(Protocols.GOVEE_STREAM_ON))
        assertArrayEquals(hex("BB 00 01 B1 00 0B"), Base64.getDecoder().decode(Protocols.GOVEE_STREAM_OFF))
        val p = Protocols.goveeDreamView(hex("FF 00 00 00 FF 00"), 2)
        val head = hex("BB 00 FA B0 00 02 FF 00 00 00 FF 00")
        var x = 0; for (b in head) x = x xor (b.toInt() and 0xFF)
        assertArrayEquals(head + byteArrayOf(x.toByte()), p)
        val json = String(Protocols.goveeFrame(hex("01 02 03"), 1))
        assertTrue(json.startsWith("""{"msg":{"cmd":"razer","data":{"pt":""""))
    }

    @Test fun artDmxHeader() {
        val p = Protocols.artDmx(0x0123, 7, ByteArray(9) { it.toByte() })
        assertArrayEquals("Art-Net\u0000".toByteArray(), p.copyOfRange(0, 8))
        assertArrayEquals(hex("00 50 00 0E 07 00 23 01 00 0A"), p.copyOfRange(8, 18))   // odd 9 → 10 channels
        assertEquals(28, p.size)
        assertEquals(8, p[26].toInt())
        assertEquals(0, p[27].toInt())
        val reply = ByteArray(239)
        "Art-Net\u0000".toByteArray().copyInto(reply); reply[9] = 0x21
        reply[10] = 10; reply[11] = 0; reply[12] = 0; reply[13] = 42
        "Stage left".toByteArray().copyInto(reply, 44)
        assertEquals("Stage left" to "10.0.0.42", Protocols.parseArtPollReply(reply))
    }

    @Test fun e131Layout() {
        val cid = ByteArray(16) { (it + 1).toByte() }
        val p = Protocols.e131(5, 9, cid, "BeatBridge", ByteArray(510) { 3 })
        assertEquals(636, p.size)
        val b = ByteBuffer.wrap(p)
        assertEquals(0x0010, b.getShort(0).toInt())
        assertArrayEquals(hex("41 53 43 2D 45 31 2E 31 37 00 00 00"), p.copyOfRange(4, 16))
        assertEquals(0x7000 or (636 - 16), b.getShort(16).toInt() and 0xFFFF)
        assertEquals(4, b.getInt(18))
        assertArrayEquals(cid, p.copyOfRange(22, 38))
        assertEquals(0x7000 or (636 - 38), b.getShort(38).toInt() and 0xFFFF)
        assertEquals(2, b.getInt(40))
        assertEquals("BeatBridge", String(p, 44, 10))
        assertEquals(100, p[108].toInt())
        assertEquals(9, p[111].toInt())
        assertEquals(5, b.getShort(113).toInt())
        assertEquals(0x7000 or (636 - 115), b.getShort(115).toInt() and 0xFFFF)
        assertEquals(0x02, p[117].toInt()); assertEquals(0xA1, p[118].toInt() and 0xFF)
        assertEquals(1, b.getShort(121).toInt()); assertEquals(511, b.getShort(123).toInt())
        assertEquals(0, p[125].toInt()); assertEquals(3, p[126].toInt())
        assertEquals("239.255.1.44", Protocols.sacnMulticast(300))
    }

    @Test fun lifxHeaderAndColour() {
        val mac = hex("D0 73 D5 01 02 03")
        val p = Protocols.lifx(Protocols.LIFX_SET_COLOR, 0x01020304, mac, 5, Protocols.lifxSetColor(255, 0, 0, 50))
        val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(49, b.getShort(0).toInt())
        assertEquals(0x1400, b.getShort(2).toInt())            // protocol 1024 + addressable, not tagged
        assertEquals(0x01020304, b.getInt(4))
        assertArrayEquals(mac, p.copyOfRange(8, 14))
        assertEquals(5, p[23].toInt())
        assertEquals(102, b.getShort(32).toInt())
        assertEquals(0, b.getShort(37).toInt())                // hue of red
        assertEquals(-1, b.getShort(39).toInt())               // full saturation (65535)
        assertEquals(-1, b.getShort(41).toInt())               // full brightness
        assertEquals(3500, b.getShort(43).toInt())
        assertEquals(50, b.getInt(45))
        val bcast = ByteBuffer.wrap(Protocols.lifx(2, 1, null, 0)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x3400, bcast.getShort(2).toInt())         // tagged
        val hsb = Protocols.hsbk(0, 0, 255)
        assertEquals(43690, hsb[0])                             // blue = 240°
        val z = Protocols.lifxExtendedZones(ByteArray(300) { if (it % 3 == 1) -1 else 0 }, 2, 50, 30)
        assertEquals(664, z.size)
        assertEquals(2, ByteBuffer.wrap(z).order(ByteOrder.LITTLE_ENDIAN).getShort(5).toInt())
        assertEquals(50, z[7].toInt())
    }

    // ---- layouts ------------------------------------------------------------------------------

    private fun dev(kind: DeviceKind, host: String, leds: Int) = Device(host, host, leds, true, kind)

    @Test fun layoutsSliceTheShow() {
        val strip = dev(DeviceKind.WLED, "10.0.0.1", 120)
        val bars = dev(DeviceKind.GOVEE, "10.0.0.2", 15)
        val bulb = dev(DeviceKind.LIFX, "10.0.0.3", 1)
        val hue = dev(DeviceKind.HUE, "10.0.0.4", 3)
        val all = listOf(strip, bars, bulb, hue)

        val same = Swarm.plan(all, SwarmLayout.SAME)
        assertEquals(4, same.canvases.size)
        assertTrue(same.slices.all { it.direct })

        val span = Swarm.plan(all, SwarmLayout.SPAN)
        assertEquals(1, span.canvases.size)
        assertEquals(120 + 15 + 8 + 8, span.canvases[0].pixels)
        assertEquals(listOf(0, 120, 135, 143), span.slices.map { it.start })
        assertEquals(listOf(true, true, false, false), span.slices.map { it.direct })

        val roles = Swarm.plan(all, SwarmLayout.ROLES)
        val wash = roles.canvases.single { it.role == CanvasRole.WASH }
        assertEquals(16, wash.pixels)                                   // the bulb and the Hue area
        assertEquals(2, roles.canvases.count { it.role == CanvasRole.DETAIL })
        assertEquals(setOf(bulb.id, hue.id), roles.slices.filter { it.canvasId == wash.id }.map { it.deviceId }.toSet())
        // One light: always its own canvas.
        assertEquals(CanvasRole.DEVICE, Swarm.plan(listOf(bulb), SwarmLayout.ROLES).canvases.single().role)
    }

    @Test fun resamplerAveragesInLinearLightAndSmooths() {
        val r = Resampler(Slice("x", "c", 0, 8, 1))
        val canvas = ByteArray(24)
        for (i in 0 until 4) canvas[i * 3] = -1                         // half the patch full red
        var out = byteArrayOf()
        repeat(60) { out = r.apply(canvas, 1 / 60f) }
        // Linear-light mean of 1 and 0 is 0.5 → sRGB ≈ 186, not 128.
        assertTrue("red ${out[0].toInt() and 0xFF}", (out[0].toInt() and 0xFF) in 180..192)
        // Falls slower than it rises.
        val dark = ByteArray(24)
        val after = r.apply(dark, 1 / 60f)[0].toInt() and 0xFF
        assertTrue("after one dark frame $after", after in 120..185)
        val direct = Resampler(Slice("y", "c", 2, 3, 3)).apply(ByteArray(15) { it.toByte() }, 0.016f)
        assertArrayEquals(ByteArray(9) { (it + 6).toByte() }, direct)
    }

    // ---- outputs on localhost ------------------------------------------------------------------

    private fun receiver(port: Int = 0) = DatagramSocket(port).apply { soTimeout = 2000 }
    private fun DatagramSocket.next(): ByteArray { val b = ByteArray(2048); val p = DatagramPacket(b, b.size); receive(p); return b.copyOf(p.length) }

    @Test fun ddpReachesAFakeWled() {
        // DDP goes to the fixed port 4048; skip if it is taken on this machine.
        val rx = runCatching { receiver(4048) }.getOrNull() ?: return
        rx.use {
            val o = WledDdpOutput("127.0.0.1")
            try {
                o.send(ByteArray(600 * 3) { 7 }, 600)
                val a = it.next(); val b = it.next()
                assertEquals(0x40, a[0].toInt())                       // first packet: no push
                assertEquals(0x41, b[0].toInt())                       // last packet: push
                assertEquals(10 + 480 * 3, a.size); assertEquals(10 + 120 * 3, b.size)
            } finally { o.close() }
        }
    }

    @Test fun rateLimitsAndKeepsOnlyTheNewestFrame() {
        val rx = runCatching { receiver(Protocols.ARTNET_PORT) }.getOrNull() ?: return
        rx.use {
            val o = ArtNetOutput("127.0.0.1", mapOf("universe" to "3"))
            try {
                // 200 frames as fast as possible: at 44 fps only a handful may go out.
                val t0 = System.nanoTime()
                for (i in 0 until 200) { o.send(ByteArray(200 * 3) { i.toByte() }, 200); Thread.sleep(1) }
                val seconds = (System.nanoTime() - t0) / 1e9
                Thread.sleep(100)
                it.soTimeout = 100
                val got = ArrayList<ByteArray>()
                while (true) { got += runCatching { it.next() }.getOrNull() ?: break }
                // Two universes per frame (170 + 30 pixels).
                val frames = got.size / 2
                assertTrue("$frames frames in $seconds s", frames <= 44 * seconds + 3)
                assertEquals(3, got[0][14].toInt()); assertEquals(4, got[1][14].toInt())
                assertEquals(199.toByte(), got.last()[18])                 // the newest frame got through
                assertTrue(o.online)
            } finally { o.close() }
        }
    }

    @Test fun sacnAndGoveeAndLifxSendWhatTheySay() {
        val sacn = runCatching { receiver(Protocols.SACN_PORT) }.getOrNull()
        sacn?.use {
            val o = SacnOutput("127.0.0.1", mapOf("universe" to "7"))
            try {
                o.send(ByteArray(30) { 9 }, 10)
                val p = it.next()
                assertEquals(7, ByteBuffer.wrap(p).getShort(113).toInt())
                assertEquals(31, ByteBuffer.wrap(p).getShort(123).toInt())
            } finally { o.close() }
        }
        val gov = runCatching { receiver(Protocols.GOVEE_CONTROL_PORT) }.getOrNull()
        gov?.use {
            val o = GoveeOutput("127.0.0.1", emptyMap())
            try {
                o.send(ByteArray(30) { 5 }, 10)
                val first = String(it.next()); val second = String(it.next()); val third = String(it.next())
                assertTrue(first.contains("devStatus")); assertTrue(second.contains("brightness"))
                assertTrue(third.contains(Protocols.GOVEE_STREAM_ON))
                val frame = String(it.next())
                val pt = Regex("\"pt\":\"([^\"]+)\"").find(frame)!!.groupValues[1]
                val bytes = Base64.getDecoder().decode(pt)
                assertEquals(10, bytes[5].toInt())
            } finally { o.close() }
            // Closing takes the light out of streaming mode.
            assertTrue(generateSequence { runCatching { String(it.next()) }.getOrNull() }.any { s -> s.contains(Protocols.GOVEE_STREAM_OFF) })
        }
        val lifx = runCatching { receiver(Protocols.LIFX_PORT) }.getOrNull()
        lifx?.use {
            val o = LifxOutput("127.0.0.1", mapOf("zones" to "100", "mac" to "d073d5010203"))
            try {
                o.send(ByteArray(300) { 1 }, 100)
                val types = (0 until 3).map { _ -> ByteBuffer.wrap(it.next()).order(ByteOrder.LITTLE_ENDIAN).getShort(32).toInt() }
                assertEquals(listOf(117, 510, 510), types)                     // power on, then 82 + 18 zones
            } finally { o.close() }
        }
    }

    @Test fun managerFollowsTheDeviceList() {
        val made = ArrayList<String>()
        val closed = ArrayList<String>()
        class Fake(val n: String) : LightOutput {
            var frames = 0
            override val status = ""
            override val online = true
            override fun send(rgb: ByteArray, pixels: Int) { frames++ }
            override fun close() { closed += n }
        }
        val fakes = HashMap<String, Fake>()
        val m = OutputManager { d -> made += d.host; Fake(d.host).also { fakes[d.host] = it } }
        val a = dev(DeviceKind.GOVEE, "a", 10); val b = dev(DeviceKind.LIFX, "b", 1)
        val plan = m.sync(listOf(a, b), SwarmLayout.SPAN)
        m.send(mapOf(plan.canvases[0].id to ByteArray(plan.canvases[0].pixels * 3)), 0.016f)
        assertEquals(1, fakes["a"]!!.frames); assertEquals(1, fakes["b"]!!.frames)
        m.sync(listOf(a, b), SwarmLayout.SPAN)
        assertEquals(listOf("a", "b"), made)                                     // nothing re-created
        a.props["segments"] = "12"                                               // settings changed → new output
        m.sync(listOf(a), SwarmLayout.SPAN)
        assertEquals(listOf("a", "b", "a"), made)
        assertEquals(setOf("a", "b"), closed.toSet())
        assertTrue(a.online)
    }

    @Test fun discoveryMergesWithoutDuplicates() {
        val cfg = ShowConfig()
        cfg.devices += Device("Desk", "10.0.0.5", 90)
        val found = Discovery.dedupe(listOf(
            FoundDevice(DeviceKind.WLED, "Desk", "10.0.0.5", 60),
            FoundDevice(DeviceKind.ARTNET, "WLED-Art", "10.0.0.5", 170),        // the same WLED answering ArtPoll
            FoundDevice(DeviceKind.GOVEE, "Govee H6199", "10.0.0.6", 15),
            FoundDevice(DeviceKind.GOVEE, "Govee H6199", "10.0.0.6", 15),
            FoundDevice(DeviceKind.HUE, "Hue bridge", "10.0.0.7", 1, mapOf("needsPairing" to "true")),
        ))
        assertEquals(3, found.size)
        val added = Discovery.addFound(cfg, found)
        assertEquals(listOf(DeviceKind.GOVEE, DeviceKind.HUE), added.map { it.kind })
        assertTrue(added[0].enabled); assertTrue(!added[1].enabled)
        assertEquals(3, cfg.devices.size)
    }

    @Test fun oldConfigsLoadAsWled() {
        val cfg = ShowConfig()
        cfg.devicesFromList(listOf(mapOf("name" to "Old", "host" to "10.0.0.9", "leds" to 30)))
        assertEquals(DeviceKind.WLED, cfg.devices[0].kind)
        cfg.devices += Device("Bars", "10.0.0.6", 15, true, DeviceKind.GOVEE, mapOf("segments" to "15"))
        val again = ShowConfig()
        again.devicesFromList(MiniJson.parse(MiniJson.stringify(cfg.devicesToList())) as List<*>)
        assertEquals(DeviceKind.GOVEE, again.devices[1].kind)
        assertEquals("15", again.devices[1].props["segments"])
        cfg.swarmLayout = SwarmLayout.SPAN
        val c2 = ShowConfig(); c2.applyMap(cfg.toMap())
        assertEquals(SwarmLayout.SPAN, c2.swarmLayout)
        // wledIp follows the first WLED, not the first device.
        val mixed = ShowConfig()
        mixed.devices += Device("Bars", "10.0.0.6", 15, true, DeviceKind.GOVEE)
        mixed.devices += Device("Strip", "10.0.0.8", 60)
        assertEquals("10.0.0.8", mixed.wledIp)
    }
}
