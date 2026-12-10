package app.beatbridge

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class WledControlTest {
    // Trimmed from a real WLED 0.15 `/json` response.
    private val sample = """
    {"state":{"on":true,"bri":128,"transition":7,"ps":3,"pl":-1,"nl":{"on":false,"dur":60,"mode":1,"tbri":0,"rem":-1},
      "udpn":{"send":false,"recv":true},"lor":0,"mainseg":0,
      "seg":[{"id":0,"start":0,"stop":60,"len":60,"grp":1,"spc":0,"of":0,"on":true,"frz":false,"bri":255,"cct":127,"n":"Desk",
              "col":[[255,160,0],[0,0,0],[0,0,0]],"fx":9,"sx":128,"ix":200,"pal":11,"c1":128,"sel":true,"rev":false,"mi":true},
             {"id":1,"start":60,"stop":120,"len":60,"on":false,"bri":100,"col":["0000FF",[1,2,3]],"fx":0,"sx":10,"ix":20,"pal":0,"sel":false,"rev":true,"mi":false}]},
     "info":{"ver":"0.15.0","vid":2412100,"leds":{"count":120,"pwr":0,"fps":42},"str":false,"name":"Living room","udpport":21324,
      "live":true,"lm":"DDP 192.168.1.20","lip":"192.168.1.20","ws":0,"fxcount":187,"palcount":71,
      "wifi":{"bssid":"x","rssi":-60,"signal":80,"channel":6},"arch":"esp32","core":"v3.3.6","freeheap":150000,"uptime":3600,
      "u":{"AudioReactive":["on"]},"mac":"aabbccddeeff","ip":"192.168.1.50"},
     "effects":["Solid","Blink","Breathe"],"palettes":["Default","* Random Cycle","Party"]}
    """.trimIndent()

    @Test fun parsesSnapshot() {
        val s = WledControl.parseSnapshot(sample)
        assertTrue(s.state.on); assertEquals(128, s.state.bri); assertEquals(3, s.state.preset)
        assertEquals(2, s.state.segments.size)
        val a = s.state.segments[0]
        assertEquals("Desk", a.label); assertEquals(60, a.length); assertEquals(0xFFA000, a.colors[0])
        assertEquals(9, a.fx); assertEquals(11, a.pal); assertEquals(200, a.intensity); assertTrue(a.mirror); assertTrue(a.selected)
        val b = s.state.segments[1]
        assertFalse(b.on); assertEquals("Segment 2", b.label); assertEquals(0x0000FF, b.colors[0]); assertEquals(0x010203, b.colors[1]); assertTrue(b.reverse)
        assertEquals(a, s.state.mainSegment)
        assertTrue(s.info.live); assertEquals("DDP 192.168.1.20", s.info.liveSource); assertEquals(80, s.info.wifiSignal); assertEquals(120, s.info.leds)
        assertEquals(listOf("Solid", "Blink", "Breathe"), s.effects)
    }

    @Test fun parsesPresets() {
        val p = WledControl.parsePresets("""{"0":{},"3":{"n":"Party","ql":"P","on":true},"1":{"n":"","win":"T=1"},"2":{"playlist":{"ps":[1,3]},"n":"Loop"}}""")
        assertEquals(listOf(1, 2, 3), p.map { it.id })
        assertEquals(listOf("Preset 1", "Loop", "Party"), p.map { it.name })
        assertEquals("P", p[2].quickLabel)
    }

    @Test fun sendsTheRightRequests() {
        val bodies = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            if (ex.requestMethod == "POST") bodies += ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val out = """{"on":true,"bri":40,"seg":[{"id":0,"start":0,"stop":10,"col":[[1,2,3]]}]}""".toByteArray()
            ex.sendResponseHeaders(200, out.size.toLong()); ex.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            val host = "127.0.0.1:${server.address.port}"
            val st = WledControl.brightness(host, 40)
            assertEquals(40, st.bri)
            WledControl.color(host, 1, 1, 0x112233)
            WledControl.preset(host, 4)
            WledControl.segment(host, 0, mapOf("fx" to 12, "sx" to 99))
            assertTrue(bodies[0].contains("\"bri\":40") && bodies[0].contains("\"v\":true"))
            assertTrue(bodies[1], bodies[1].contains("\"col\":[[],[17,34,51]]") && bodies[1].contains("\"id\":1"))
            assertTrue(bodies[2].contains("\"ps\":4"))
            assertTrue(bodies[3].contains("\"fx\":12") && bodies[3].contains("\"sx\":99") && bodies[3].contains("\"id\":0"))
        } finally { server.stop(0) }
    }
}
