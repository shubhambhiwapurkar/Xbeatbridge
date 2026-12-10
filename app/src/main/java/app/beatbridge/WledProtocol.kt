package app.beatbridge

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Byte layouts WLED understands. Pure functions so they can be unit-tested. */
object WledProtocol {
    const val SYNC_PORT = 11988
    const val SYNC_MULTICAST = "239.0.0.1"
    const val SYNC_PACKET_SIZE = 44
    const val DDP_PORT = 4048
    const val DDP_HEADER = 10
    const val DDP_MAX_PIXELS_PER_PACKET = 480

    /**
     * WLED AudioReactive "V2" sync packet (header "00002"), 44 bytes, little-endian.
     * Layout from wled00 usermods/audioreactive/audio_reactive.h, struct audioSyncPacket:
     *  0 header[6] | 6 reserved1[2] | 8 float sampleRaw | 12 float sampleSmth |
     * 16 u8 samplePeak | 17 u8 reserved2 | 18 u8 fftResult[16] | 34 u16 reserved3 |
     * 36 float FFT_Magnitude | 40 float FFT_MajorPeak
     */
    fun syncPacket(f: AudioFrame, beatLatched: Boolean, out: ByteArray = ByteArray(SYNC_PACKET_SIZE)): ByteArray {
        require(out.size == SYNC_PACKET_SIZE)
        out.fill(0)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        "00002".forEachIndexed { i, c -> out[i] = c.code.toByte() }   // out[5] stays 0 (C string terminator)
        bb.putFloat(8, f.volumeRaw)
        bb.putFloat(12, f.volumeSmooth)
        out[16] = if (beatLatched) 1 else 0
        for (i in 0 until 16) out[18 + i] = f.bands[i].coerceIn(0, 254).toByte()
        bb.putFloat(36, f.peakMagnitude)
        bb.putFloat(40, f.majorPeakHz.coerceIn(1f, 11025f))
        return out
    }

    /**
     * Splits an RGB buffer (3 bytes per pixel) into DDP packets. The last packet carries the
     * PUSH flag so WLED shows the frame only once all of it has arrived.
     * DDP spec: http://www.3waylabs.com/ddp/
     */
    fun ddpPackets(rgb: ByteArray, pixelCount: Int, sequence: Int): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        val totalBytes = pixelCount * 3
        var offset = 0
        val maxBytes = DDP_MAX_PIXELS_PER_PACKET * 3
        while (offset < totalBytes) {
            val len = minOf(maxBytes, totalBytes - offset)
            val last = offset + len >= totalBytes
            val p = ByteArray(DDP_HEADER + len)
            p[0] = (0x40 or (if (last) 0x01 else 0)).toByte()   // version 1, push on last
            p[1] = (sequence and 0x0F).toByte()
            p[2] = 0x0B                                         // RGB, 8 bits per channel
            p[3] = 0x01                                         // default output device
            p[4] = (offset ushr 24).toByte(); p[5] = (offset ushr 16).toByte()
            p[6] = (offset ushr 8).toByte(); p[7] = offset.toByte()
            p[8] = (len ushr 8).toByte(); p[9] = len.toByte()
            System.arraycopy(rgb, offset, p, DDP_HEADER, len)
            packets += p
            offset += len
        }
        return packets
    }
}
