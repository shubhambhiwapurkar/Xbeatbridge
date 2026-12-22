package app.beatbridge.devices.nanoleaf

import app.beatbridge.MiniJson
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Nanoleaf OpenAPI (Light Panels, Canvas, Shapes, Elements, Lines): packets, layout and HTTP.
 *
 * Sources: Nanoleaf OpenAPI docs (forum.nanoleaf.me/docs, "External Control (extControl) Streaming");
 * checked against OpenRGB's NanoleafController.cpp (gitlab.com/CalcProgrammer1/OpenRGB) and LedFx's
 * ledfx/devices/nanoleaf.py:
 * - v1 (Light Panels, model NL22): PUT /effects with extControlVersion "v1" answers with
 *   streamControlIpAddr/Port. Datagram: nPanels (1 byte), then per panel 7 bytes:
 *   panelId, nFrames (1), R, G, B, W, transitionTime (×100 ms).
 * - v2 (everything newer): no answer body, stream to the device on UDP 60222. Datagram:
 *   nPanels (uint16 BE), then per panel 8 bytes: panelId (uint16 BE), R, G, B, W,
 *   transitionTime (uint16 BE, ×100 ms).
 * - The effect a panel names while it streams is "*ExtControl*" (GET /effects/select).
 */
object NanoleafProtocol {
    const val API_PORT = 16021
    const val STREAM_PORT_V2 = 60222
    const val EXT_CONTROL_EFFECT = "*ExtControl*"
    /** Model id of the original Light Panels (Aurora), the only one on the v1 stream protocol. */
    const val LIGHT_PANELS_MODEL = "NL22"

    /** Shape types with no light of their own: controllers, connectors, the Rhythm module. */
    val NO_LIGHT_SHAPES = setOf(1, 12, 16, 19, 20)

    fun protoForModel(model: String?): String = if (model == LIGHT_PANELS_MODEL) "v1" else "v2"

    fun extControlBody(proto: String): String =
        """{"write":{"command":"display","animType":"extControl","extControlVersion":"$proto"}}"""

    /**
     * Fills [out] with a v2 datagram for [ids] whose colours are [rgb] (3 bytes per panel, same
     * order). Returns the datagram length. [out] must hold at least 2 + 8 × ids.size bytes.
     */
    fun packetV2(ids: IntArray, rgb: ByteArray, transition: Int = 0, out: ByteArray = ByteArray(2 + 8 * ids.size)): Int {
        val n = ids.size
        out[0] = (n ushr 8).toByte(); out[1] = n.toByte()
        var o = 2
        for (i in 0 until n) {
            out[o] = (ids[i] ushr 8).toByte(); out[o + 1] = ids[i].toByte()
            out[o + 2] = rgb[i * 3]; out[o + 3] = rgb[i * 3 + 1]; out[o + 4] = rgb[i * 3 + 2]
            out[o + 5] = 0
            out[o + 6] = (transition ushr 8).toByte(); out[o + 7] = transition.toByte()
            o += 8
        }
        return o
    }

    /** v1 datagram (at most 255 panels). [out] must hold at least 1 + 7 × ids.size bytes. */
    fun packetV1(ids: IntArray, rgb: ByteArray, transition: Int = 0, out: ByteArray = ByteArray(1 + 7 * ids.size)): Int {
        val n = minOf(ids.size, 255)
        out[0] = n.toByte()
        var o = 1
        for (i in 0 until n) {
            out[o] = ids[i].toByte(); out[o + 1] = 1
            out[o + 2] = rgb[i * 3]; out[o + 3] = rgb[i * 3 + 1]; out[o + 4] = rgb[i * 3 + 2]
            out[o + 5] = 0; out[o + 6] = transition.toByte()
            o += 7
        }
        return o
    }

    class Panel(val id: Int, val x: Double, val y: Double, val shapeType: Int)

    /** Parses GET /panelLayout/layout (or the "layout" object of GET /api/v1/<token>). */
    fun parseLayout(json: String): List<Panel> {
        val root = MiniJson.parse(json) as? Map<*, *> ?: return emptyList()
        val layout = (root["positionData"] as? List<*>)
            ?: (((root["panelLayout"] as? Map<*, *>)?.get("layout") as? Map<*, *>)?.get("positionData") as? List<*>)
            ?: ((root["layout"] as? Map<*, *>)?.get("positionData") as? List<*>)
            ?: return emptyList()
        return layout.mapNotNull { p ->
            val m = p as? Map<*, *> ?: return@mapNotNull null
            val id = (m["panelId"] as? Number)?.toInt() ?: return@mapNotNull null
            Panel(id, (m["x"] as? Number)?.toDouble() ?: 0.0, (m["y"] as? Number)?.toDouble() ?: 0.0, (m["shapeType"] as? Number)?.toInt() ?: -1)
        }
    }

    /**
     * Panels with a light, in show order. Long layouts run along their main axis (left → right,
     * or bottom → top when upright); round-ish layouts go clockwise around their centre starting
     * on the left, so a sweep along the canvas travels around the shape.
     */
    fun orderPanels(panels: List<Panel>): IntArray {
        val lit = panels.filter { it.id != 0 && it.shapeType !in NO_LIGHT_SHAPES }.distinctBy { it.id }
        if (lit.size <= 2) return lit.sortedWith(compareBy({ it.x }, { it.y })).map { it.id }.toIntArray()
        val cx = lit.sumOf { it.x } / lit.size
        val cy = lit.sumOf { it.y } / lit.size
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (p in lit) { val dx = p.x - cx; val dy = p.y - cy; sxx += dx * dx; syy += dy * dy; sxy += dx * dy }
        val theta = 0.5 * atan2(2 * sxy, sxx - syy)
        val tr = sxx + syy
        val det = sxx * syy - sxy * sxy
        val disc = sqrt(maxOf(0.0, tr * tr / 4 - det))
        val l1 = tr / 2 + disc
        val l2 = tr / 2 - disc
        val round = l1 <= 0 || l2 / l1 > 0.55
        if (round) {
            // Angle from the left (π), clockwise (y grows upwards in Nanoleaf coordinates).
            return lit.sortedBy { p ->
                val a = atan2(p.y - cy, p.x - cx)
                var d = Math.PI - a          // 0 at the left, growing clockwise
                while (d < 0) d += 2 * Math.PI
                while (d >= 2 * Math.PI) d -= 2 * Math.PI
                d
            }.map { it.id }.toIntArray()
        }
        var ux = cos(theta); var uy = sin(theta)
        if (if (kotlin.math.abs(uy) > kotlin.math.abs(ux)) uy < 0 else ux < 0) { ux = -ux; uy = -uy }
        return lit.sortedWith(compareBy({ (it.x - cx) * ux + (it.y - cy) * uy }, { -(it.x - cx) * uy + (it.y - cy) * ux }))
            .map { it.id }.toIntArray()
    }

    /**
     * Each of [n] panels gets the average of its share of the canvas ([pixels] pixels, 3 bytes
     * each), averaged in linear light so a red and a green pixel make a bright yellow, not a
     * muddy one. Writes 3 × n bytes to [out].
     */
    fun slices(rgb: ByteArray, pixels: Int, n: Int, out: ByteArray) {
        if (n <= 0) return
        val px = minOf(pixels, rgb.size / 3)
        if (px <= 0) { java.util.Arrays.fill(out, 0, n * 3, 0); return }
        for (i in 0 until n) {
            var from = (i.toLong() * px / n).toInt()
            var to = ((i + 1).toLong() * px / n).toInt()
            if (to <= from) { from = minOf(from, px - 1); to = from + 1 }
            var r = 0f; var g = 0f; var b = 0f
            for (j in from until to) {
                r += LIN[rgb[j * 3].toInt() and 0xFF]; g += LIN[rgb[j * 3 + 1].toInt() and 0xFF]; b += LIN[rgb[j * 3 + 2].toInt() and 0xFF]
            }
            val c = (to - from).toFloat()
            out[i * 3] = toByte(r / c); out[i * 3 + 1] = toByte(g / c); out[i * 3 + 2] = toByte(b / c)
        }
    }

    /** sRGB-ish gamma 2.2 table, byte → linear 0..1. */
    internal val LIN = FloatArray(256) { Math.pow(it / 255.0, 2.2).toFloat() }
    internal fun toByte(lin: Float): Byte = (Math.pow(lin.coerceIn(0f, 1f).toDouble(), 1 / 2.2) * 255 + 0.5).toInt().coerceIn(0, 255).toByte()

    class HttpReply(val code: Int, val body: String)

    /** Small blocking HTTP call; code -1 when the device can't be reached. Never follows redirects. */
    fun http(method: String, url: String, body: String? = null, timeoutMs: Int = 2000): HttpReply = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        c.requestMethod = method
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val text = runCatching { (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: "" }.getOrDefault("")
        c.disconnect()
        HttpReply(code, text)
    } catch (e: Exception) {
        HttpReply(-1, e.message ?: "")
    }

    fun apiUrl(host: String, port: Int, token: String) = "http://${hostPart(host)}:$port/api/v1/$token"
    internal fun hostPart(host: String) = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
}
