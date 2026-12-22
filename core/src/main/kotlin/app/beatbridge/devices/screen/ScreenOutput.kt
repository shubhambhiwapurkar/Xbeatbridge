package app.beatbridge.devices.screen

import app.beatbridge.devices.LightOutput

/**
 * Drives one browser screen (see [ScreenServer]). [props] needs "id", the id from
 * [ScreenServer.connected]. Uses [ScreenServer.shared], starting it if the app hasn't
 * ([ScreenServer.ensureShared]). [send] copies the frame and returns: the browser's own thread
 * sends it, resampled to as many pixels as the page shows, at up to 60 fps.
 */
class ScreenOutput(props: Map<String, String>, private val server: ScreenServer = ScreenServer.ensureShared()) : LightOutput {
    val id: String = props["id"].orEmpty()
    @Volatile private var closed = false

    override val online: Boolean get() = !closed && id.isNotEmpty() && server.isConnected(id)

    override val status: String get() = when {
        closed -> "Closed"
        id.isEmpty() -> "Not linked to a screen"
        server.isConnected(id) -> ""
        else -> "Not connected. Open ${server.url() ?: "the light page"} on that screen."
    }

    override fun send(rgb: ByteArray, pixels: Int) {
        if (closed || id.isEmpty()) return
        server.publish(id, rgb, pixels)
    }

    override fun close() { closed = true }
}
