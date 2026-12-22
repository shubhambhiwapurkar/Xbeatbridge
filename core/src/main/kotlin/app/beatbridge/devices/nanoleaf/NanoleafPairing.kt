package app.beatbridge.devices.nanoleaf

import app.beatbridge.MiniJson

/**
 * Pairing: the user holds the Nanoleaf's power button for 5–7 seconds until the lights flash,
 * then the app calls [pair] within 30 seconds. Nanoleaf answers 403 while it isn't in pairing
 * mode, so the UI can call [pair] every second or two until it stops saying [Result.NeedsButton].
 */
object NanoleafPairing {
    sealed class Result {
        /** Not in pairing mode yet: hold the power button 5–7 s until the lights flash. */
        object NeedsButton : Result()
        /** Paired. [props] go into the device: token, port, panels, proto, model (and name when known). */
        class Success(val token: String, val props: Map<String, String>, val panelCount: Int, val name: String?) : Result()
        class Error(val message: String) : Result()
    }

    const val INSTRUCTIONS = "Hold the power button on the Nanoleaf controller for 5–7 seconds until the lights flash, then tap Pair."

    fun pair(host: String, port: Int = NanoleafProtocol.API_PORT): Result {
        val r = NanoleafProtocol.http("POST", "http://${NanoleafProtocol.hostPart(host)}:$port/api/v1/new", "", 4000)
        return when {
            r.code == -1 -> Result.Error("Can't reach the Nanoleaf at $host")
            r.code == 403 || r.code == 401 -> Result.NeedsButton
            r.code / 100 != 2 -> Result.Error("Nanoleaf refused pairing (HTTP ${r.code})")
            else -> {
                val token = parseToken(r.body) ?: return Result.Error("Nanoleaf sent an unexpected answer")
                when (val l = layout(host, port, token)) {
                    is Result.Error -> l
                    is Result.Success -> l
                    else -> Result.Error("Couldn't read the panel layout")
                }
            }
        }
    }

    fun parseToken(body: String): String? =
        (runCatching { MiniJson.parse(body) }.getOrNull() as? Map<*, *>)?.get("auth_token")?.toString()?.takeIf { it.isNotBlank() }

    /**
     * Reads the device info and panel layout with an existing [token] (also used to refresh the
     * layout after panels are added). Devices without a layout (Matter "Essentials" strips and
     * bulbs) are addressed by LED index from GET /length.
     */
    fun layout(host: String, port: Int, token: String): Result {
        val base = NanoleafProtocol.apiUrl(host, port, token)
        val info = NanoleafProtocol.http("GET", base, timeoutMs = 4000)
        if (info.code == 401 || info.code == 403) return Result.Error("The Nanoleaf forgot this pairing: pair again")
        if (info.code / 100 != 2) return Result.Error("Can't read the Nanoleaf's info (HTTP ${info.code})")
        return fromInfo(info.body, token, port) {
            NanoleafProtocol.http("GET", "$base/length").takeIf { it.code / 100 == 2 }?.body
        }
    }

    /** Builds the result from GET /api/v1/<token> ([infoJson]); [length] fetches GET /length for layout-less devices. */
    fun fromInfo(infoJson: String, token: String, port: Int, length: () -> String? = { null }): Result {
        val info = runCatching { MiniJson.parse(infoJson) }.getOrNull() as? Map<*, *>
            ?: return Result.Error("Nanoleaf sent an unexpected answer")
        val model = info["model"]?.toString()
        val name = info["name"]?.toString()
        var ids = NanoleafProtocol.orderPanels(NanoleafProtocol.parseLayout(infoJson))
        if (ids.isEmpty()) {
            val n = length()?.let { (runCatching { MiniJson.parse(it) }.getOrNull() as? Map<*, *>)?.get("numLEDs") as? Number }?.toInt() ?: 0
            ids = IntArray(n) { it }
        }
        if (ids.isEmpty()) return Result.Error("No panels found on this Nanoleaf")
        val props = buildMap {
            put("token", token)
            put("port", port.toString())
            put("panels", ids.joinToString(","))
            put("proto", NanoleafProtocol.protoForModel(model))
            if (model != null) put("model", model)
        }
        return Result.Success(token, props, ids.size, name)
    }
}
