package app.beatbridge

/**
 * A smooth, looping colour gradient. Colours are evenly spaced and the last blends back into
 * the first, so scrolling effects never show a seam.
 */
class Palette(val name: String, vararg colors: Int) {
    private val r = FloatArray(colors.size) { ((colors[it] shr 16) and 0xFF) / 255f }
    private val g = FloatArray(colors.size) { ((colors[it] shr 8) and 0xFF) / 255f }
    private val b = FloatArray(colors.size) { (colors[it] and 0xFF) / 255f }
    val argb: IntArray = IntArray(colors.size) { colors[it] or (0xFF shl 24) }

    /** Writes the colour at [t] (wraps around 0..1) scaled by [v] into [out] at [i]*3. */
    fun sample(t: Float, v: Float, out: FloatArray, i: Int) {
        val n = r.size
        var x = t - kotlin.math.floor(t)
        x *= n
        val i0 = x.toInt().coerceIn(0, n - 1)
        val i1 = (i0 + 1) % n
        var f = x - i0
        f = f * f * (3 - 2 * f)            // smoothstep: softer blends between stops
        out[i * 3] = (r[i0] + (r[i1] - r[i0]) * f) * v
        out[i * 3 + 1] = (g[i0] + (g[i1] - g[i0]) * f) * v
        out[i * 3 + 2] = (b[i0] + (b[i1] - b[i0]) * f) * v
    }

    /** Same, but adds to what is already there (for layered effects). */
    fun add(t: Float, v: Float, out: FloatArray, i: Int) {
        val r0 = out[i * 3]; val g0 = out[i * 3 + 1]; val b0 = out[i * 3 + 2]
        sample(t, v, out, i)
        out[i * 3] += r0; out[i * 3 + 1] += g0; out[i * 3 + 2] += b0
    }

    /** ARGB int of the colour at [t], for drawing previews. */
    fun colorAt(t: Float): Int {
        val tmp = FloatArray(3)
        sample(t, 1f, tmp, 0)
        return (0xFF shl 24) or ((tmp[0] * 255).toInt() shl 16) or ((tmp[1] * 255).toInt() shl 8) or (tmp[2] * 255).toInt()
    }
}

object Palettes {
    val all = listOf(
        Palette("Rainbow", 0xFF0000, 0xFF8000, 0xFFF000, 0x00FF40, 0x00D0FF, 0x2040FF, 0xB000FF),
        Palette("Sunset", 0xFF0844, 0xFF6A00, 0xFFC300, 0xFF3D7F),
        Palette("Ocean", 0x0018FF, 0x00A8FF, 0x00FFD5, 0x0060FF),
        Palette("Neon", 0xFF00E6, 0x00F0FF, 0x7B00FF),
        Palette("Fire", 0xFF0000, 0xFF5A00, 0xFFB000, 0xFF2800),
        Palette("Aurora", 0x00FF9C, 0x00C3FF, 0x8A2BFF, 0xFF3DB4),
        Palette("Cyberpunk", 0xFF0080, 0x7000FF, 0x00E5FF),
        Palette("Vaporwave", 0xFF71CE, 0x01CDFE, 0x05FFA1, 0xB967FF),
        Palette("Forest", 0x00FF6A, 0xA8FF00, 0x00C2A8),
        Palette("Lava", 0xFF1E00, 0xC00040, 0xFF6A00, 0x8000C0),
        Palette("Ice", 0xE8F8FF, 0x7FD8FF, 0x2E8BFF, 0x6A5CFF),
        Palette("Party", 0xFF0040, 0xFFE600, 0x00FF85, 0x00A2FF, 0xB300FF),
        Palette("Candy", 0xFF4FD8, 0xFF9AE6, 0x7AF5FF, 0xFF6FB0),
        Palette("Gold", 0xFFB300, 0xFF6F00, 0xFFE08A),
        Palette("Blood moon", 0xFF0000, 0x700010, 0xFF3300),
        Palette("Toxic", 0x39FF14, 0xCCFF00, 0x00FF9F),
        Palette("Deep sea", 0x0010A0, 0x00FFE0, 0x0040FF, 0x8000FF),
        Palette("Warm white", 0xFFE4B5, 0xFFB347, 0xFFF2DC),
    )

    fun byName(name: String): Palette = all.firstOrNull { it.name == name } ?: all[0]
    fun indexOf(p: Palette) = all.indexOf(p).coerceAtLeast(0)
}
