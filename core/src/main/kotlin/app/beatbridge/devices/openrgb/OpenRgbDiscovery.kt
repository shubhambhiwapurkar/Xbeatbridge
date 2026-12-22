package app.beatbridge.devices.openrgb

import app.beatbridge.devices.DeviceKind
import app.beatbridge.devices.FoundDevice
import java.util.Collections

/**
 * Finds the PC RGB that OpenRGB controls. OpenRGB has to be running with its SDK server on
 * (OpenRGB → SDK Server → Start Server, or `OpenRGB --server`). It usually runs on the same PC,
 * so the default is localhost; pass other hosts ("192.168.1.20" or "192.168.1.20:6742") to
 * reach OpenRGB on another computer.
 *
 * Props of each [FoundDevice]: index (position in OpenRGB's list), leds, type (e.g. "Keyboard"),
 * zones ("Name:count;Name:count"), name, location, serial, direct ("1" if it has a Direct mode).
 */
object OpenRgbDiscovery {
    const val CLIENT_NAME = "BeatBridge"

    fun scan(timeoutMs: Int, hosts: List<String> = listOf("127.0.0.1")): List<FoundDevice> {
        val found = Collections.synchronizedList(ArrayList<FoundDevice>())
        val threads = hosts.distinct().map { host ->
            Thread({ runCatching { found += scanHost(host, timeoutMs) } }, "bb-openrgb-scan").apply { isDaemon = true; start() }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        for (t in threads) t.join((deadline - System.currentTimeMillis()).coerceAtLeast(1))
        return synchronized(found) { found.toList() }
    }

    private fun scanHost(hostPort: String, timeoutMs: Int): List<FoundDevice> {
        val (host, port) = splitHostPort(hostPort)
        OpenRgbSession(host, port, minOf(timeoutMs, 1500)).use { s ->
            s.handshake(CLIENT_NAME, minOf(1000, timeoutMs / 2).coerceAtLeast(200))
            val list = s.controllers(timeoutMs.coerceAtLeast(500))
            return list.mapIndexedNotNull { i, c ->
                if (c == null || c.leds <= 0) null else FoundDevice(
                    kind = DeviceKind.OPENRGB,
                    name = c.name.ifBlank { c.typeName },
                    host = hostPort.trim(),
                    leds = c.leds,
                    props = mapOf(
                        "index" to i.toString(),
                        "leds" to c.leds.toString(),
                        "type" to c.typeName,
                        "zones" to c.zones.filter { it.leds > 0 }.joinToString(";") { "${it.name.replace(";", ",").replace(":", " ")}:${it.leds}" },
                        "name" to c.name,
                        "location" to c.location,
                        "serial" to c.serial,
                        "direct" to if (c.hasDirect) "1" else "0",
                    ),
                )
            }
        }
    }
}
