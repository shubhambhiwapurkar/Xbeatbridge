package app.beatbridge.devices.hue

import app.beatbridge.MiniJson

/** One Entertainment area set up in the Hue app. Channels are ordered left to right (then front to back). */
class HueArea(
    val id: String,
    val name: String,
    /** "music", "screen", "3dspace", "monitor" or "other". */
    val type: String,
    val channelIds: IntArray,
    /** x position (-1 left … 1 right) of each entry in [channelIds]. */
    val channelX: FloatArray,
    /** "inactive" or "active" (another app may be streaming to it). */
    val status: String,
)

sealed class HuePairResult {
    /** The bridge wants its round link button pressed: ask the user, then call [HuePairing.pair] again (every ~2 s, up to 30 s). */
    object NeedsLinkButton : HuePairResult()
    /** Paired. [props] are the device props to save; [message] is set when streaming can't start yet (e.g. no Entertainment area). */
    class Paired(val props: Map<String, String>, val areas: List<HueArea>, val message: String?) : HuePairResult()
    class Failed(val message: String) : HuePairResult()
}

/**
 * Pairing with a Hue bridge for Entertainment streaming.
 *
 * 1. POST /api {"devicetype":"beatbridge#<name>","generateclientkey":true} after the link button
 *    is pressed → username (application key) and clientkey (the DTLS pre-shared key).
 * 2. GET /auth/v1 → header hue-application-id (the DTLS PSK identity).
 * 3. GET /clip/v2/resource/entertainment_configuration → the Entertainment areas.
 *
 * Props saved on the device: [P_USERNAME], [P_CLIENTKEY], [P_APP_ID], [P_CERT], [P_AREA],
 * [P_AREA_NAME], [P_CHANNELS] (count), [P_CHANNEL_IDS] (comma list, left to right), [P_BRIDGE_ID].
 */
object HuePairing {
    const val P_USERNAME = "username"
    const val P_CLIENTKEY = "clientkey"
    const val P_APP_ID = "appId"
    const val P_CERT = "cert"
    const val P_AREA = "area"
    const val P_AREA_NAME = "areaName"
    const val P_CHANNELS = "channels"
    const val P_CHANNEL_IDS = "channelIds"
    const val P_BRIDGE_ID = "bridgeId"

    const val NO_AREA = "Create an Entertainment area in the Hue app (Settings → Entertainment areas), then tap Pair again."

    /** One attempt. [deviceName] is this phone or PC, shown in the Hue app's list of connected apps. */
    fun pair(host: String, deviceName: String = "device", existing: Map<String, String> = emptyMap()): HuePairResult {
        val https = HueHttps(host)
        return pair(https, deviceName, existing) { https.fingerprint }
    }

    internal fun pair(http: HueHttp, deviceName: String, existing: Map<String, String>, cert: () -> String?): HuePairResult {
        try {
            var username = existing[P_USERNAME]
            var clientkey = existing[P_CLIENTKEY]
            if (username.isNullOrEmpty() || clientkey.isNullOrEmpty()) {
                val name = deviceName.filter { it.isLetterOrDigit() || it == ' ' || it == '-' }.take(19).ifEmpty { "device" }
                val body = MiniJson.stringify(mapOf("devicetype" to "beatbridge#$name", "generateclientkey" to true))
                val r = http.request("POST", "/api", body)
                when (val p = parsePairResponse(r.body)) {
                    is PairResponse.Ok -> { username = p.username; clientkey = p.clientkey }
                    PairResponse.LinkButton -> return HuePairResult.NeedsLinkButton
                    is PairResponse.Error -> return HuePairResult.Failed(p.message)
                }
            }
            val auth = http.request("GET", "/auth/v1", headers = mapOf("hue-application-key" to username!!))
            val appId = auth.header("hue-application-id")
                ?: return HuePairResult.Failed("This Hue bridge is too old for Entertainment streaming. Update it in the Hue app.")
            val props = LinkedHashMap(existing)
            props[P_USERNAME] = username; props[P_CLIENTKEY] = clientkey!!; props[P_APP_ID] = appId
            cert()?.let { props[P_CERT] = it }
            val areas = areas(http, username)
            val area = chooseArea(areas, existing[P_AREA])
            if (area == null) return HuePairResult.Paired(props, areas, NO_AREA)
            props.putAll(areaProps(area))
            return HuePairResult.Paired(props, areas, null)
        } catch (e: Exception) {
            return HuePairResult.Failed("Couldn't reach the Hue bridge: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Areas on a paired bridge (for an area picker). */
    fun areas(host: String, props: Map<String, String>): List<HueArea> {
        val user = props[P_USERNAME] ?: return emptyList()
        return areas(HueHttps(host, props[P_CERT]), user)
    }

    internal fun areas(http: HueHttp, username: String): List<HueArea> {
        val r = http.request("GET", "/clip/v2/resource/entertainment_configuration", headers = mapOf("hue-application-key" to username))
        return parseAreas(r.body)
    }

    /** Props for streaming to [area]; merge them into the device's props. */
    fun areaProps(area: HueArea): Map<String, String> = mapOf(
        P_AREA to area.id,
        P_AREA_NAME to area.name,
        P_CHANNELS to area.channelIds.size.toString(),
        P_CHANNEL_IDS to area.channelIds.joinToString(","),
    )

    /** The previously chosen area if it still exists, else a "music" area, else the first. */
    fun chooseArea(areas: List<HueArea>, preferred: String?): HueArea? =
        areas.firstOrNull { it.id == preferred } ?: areas.firstOrNull { it.type == "music" } ?: areas.firstOrNull()

    internal sealed class PairResponse {
        class Ok(val username: String, val clientkey: String) : PairResponse()
        object LinkButton : PairResponse()
        class Error(val message: String) : PairResponse()
    }

    internal fun parsePairResponse(body: String): PairResponse {
        val first = (runCatching { MiniJson.parse(body) }.getOrNull() as? List<*>)?.firstOrNull() as? Map<*, *>
            ?: return PairResponse.Error("Unexpected answer from the Hue bridge")
        (first["success"] as? Map<*, *>)?.let { s ->
            val u = s["username"] as? String
            val k = s["clientkey"] as? String
            return if (u != null && k != null) PairResponse.Ok(u, k)
            else PairResponse.Error("This Hue bridge didn't give a streaming key. Update it in the Hue app.")
        }
        val err = first["error"] as? Map<*, *> ?: return PairResponse.Error("Unexpected answer from the Hue bridge")
        // Type 101: "link button not pressed".
        if ((err["type"] as? Double)?.toInt() == 101) return PairResponse.LinkButton
        return PairResponse.Error("Hue bridge: ${err["description"] ?: "error"}")
    }

    internal fun parseAreas(body: String): List<HueArea> {
        val root = runCatching { MiniJson.parse(body) }.getOrNull() as? Map<*, *> ?: return emptyList()
        val data = root["data"] as? List<*> ?: return emptyList()
        return data.mapNotNull { d ->
            val m = d as? Map<*, *> ?: return@mapNotNull null
            val id = m["id"] as? String ?: return@mapNotNull null
            if (id.length != HueStream.ID_SIZE) return@mapNotNull null
            val name = ((m["metadata"] as? Map<*, *>)?.get("name") as? String) ?: (m["name"] as? String) ?: "Entertainment area"
            val chans = (m["channels"] as? List<*>).orEmpty().mapNotNull { c ->
                val cm = c as? Map<*, *> ?: return@mapNotNull null
                val cid = (cm["channel_id"] as? Double)?.toInt() ?: return@mapNotNull null
                val pos = cm["position"] as? Map<*, *>
                Triple(cid, (pos?.get("x") as? Double)?.toFloat() ?: 0f, (pos?.get("y") as? Double)?.toFloat() ?: 0f)
            }.sortedWith(compareBy({ it.second }, { it.third }, { it.first })).take(HueStream.MAX_CHANNELS)
            HueArea(
                id, name, (m["configuration_type"] as? String) ?: "other",
                chans.map { it.first }.toIntArray(), chans.map { it.second }.toFloatArray(),
                (m["status"] as? String) ?: "inactive",
            )
        }
    }
}
