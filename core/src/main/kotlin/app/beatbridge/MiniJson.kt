package app.beatbridge

/**
 * Tiny JSON reader/writer so the core has no dependencies (Android has org.json, the
 * desktop doesn't). Objects become Map<String, Any?>, arrays List<Any?>, numbers Double.
 */
object MiniJson {
    fun parse(s: String): Any? = Parser(s).run { val v = value(); ws(); v }

    fun stringify(v: Any?): String = StringBuilder().also { write(it, v) }.toString()

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> str(sb, v)
            is Boolean -> sb.append(v)
            is Float -> if (v.isFinite()) sb.append(trimNum(v.toDouble())) else sb.append("null")
            is Double -> if (v.isFinite()) sb.append(trimNum(v)) else sb.append("null")
            is Number -> sb.append(v.toString())
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, x) in v) { if (!first) sb.append(','); first = false; str(sb, k.toString()); sb.append(':'); write(sb, x) }
                sb.append('}')
            }
            is Iterable<*> -> { sb.append('['); var first = true; for (x in v) { if (!first) sb.append(','); first = false; write(sb, x) }; sb.append(']') }
            is Array<*> -> write(sb, v.asList())
            is IntArray -> write(sb, v.asList())
            is Enum<*> -> str(sb, v.name)
            else -> str(sb, v.toString())
        }
    }

    private fun trimNum(d: Double): String =
        if (d == Math.rint(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else String.format(java.util.Locale.US, "%.4f", d).trimEnd('0')

    private fun str(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
        }
        sb.append('"')
    }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            if (i >= s.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else throw IllegalArgumentException("Bad JSON at $i")
            }
        }
        fun lit(word: String, v: Any?): Any? { if (!s.startsWith(word, i)) throw IllegalArgumentException("Bad JSON at $i"); i += word.length; return v }
        fun num(): Double {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(st, i).toDouble()
        }
        fun string(): String {
            val sb = StringBuilder(); i++
            while (true) {
                if (i >= s.length) throw IllegalArgumentException("Unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        val e = s[i++]
                        when (e) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                            'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun arr(): List<Any?> {
            val out = ArrayList<Any?>(); i++; ws()
            if (s[i] == ']') { i++; return out }
            while (true) { out += value(); ws(); val c = s[i++]; if (c == ']') return out; if (c != ',') throw IllegalArgumentException("Bad JSON array at $i") }
        }
        fun obj(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>(); i++; ws()
            if (s[i] == '}') { i++; return out }
            while (true) {
                ws(); val k = string(); ws()
                if (s[i++] != ':') throw IllegalArgumentException("Expected : at $i")
                out[k] = value(); ws()
                val c = s[i++]
                if (c == '}') return out
                if (c != ',') throw IllegalArgumentException("Bad JSON object at $i")
            }
        }
    }
}
