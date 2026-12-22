package app.beatbridge.devices.hue

import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class HueResponse(val code: Int, val body: String, val headers: Map<String, List<String>>) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

/** The bridge's REST API (v1 /api and CLIP v2 /clip/v2), behind an interface so tests can fake it. */
interface HueHttp {
    fun request(method: String, path: String, body: String? = null, headers: Map<String, String> = emptyMap()): HueResponse
}

/**
 * HTTPS to one bridge. Bridges use certificates from Signify's own CA, which no system trust
 * store has, so we trust the bridge on first use: the certificate's SHA-256 is recorded in
 * [fingerprint] (saved as the "cert" prop at pairing) and later connections accept only that
 * certificate. Host names are only checked against [host] itself.
 */
class HueHttps(private val host: String, private val pinnedSha256: String? = null) : HueHttp {
    @Volatile var fingerprint: String? = null
        private set

    private val trust = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("client certificates not used")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
            val fp = sha256(leaf.encoded)
            if (pinnedSha256 != null && !pinnedSha256.equals(fp, ignoreCase = true)) {
                throw CertificateException("This isn't the Hue bridge BeatBridge paired with (certificate changed). Pair again.")
            }
            fingerprint = fp
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    private val ssl by lazy { SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) } }

    override fun request(method: String, path: String, body: String?, headers: Map<String, String>): HueResponse {
        val c = URL("https://$host$path").openConnection() as HttpsURLConnection
        c.sslSocketFactory = ssl.socketFactory
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { h, _ -> h.equals(host, ignoreCase = true) }
        return exchange(c, method, body, headers)
    }

    companion object {
        fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        internal fun exchange(c: HttpURLConnection, method: String, body: String?, headers: Map<String, String>): HueResponse {
            try {
                c.requestMethod = method
                c.connectTimeout = 3000
                c.readTimeout = 6000
                for ((k, v) in headers) c.setRequestProperty(k, v)
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                }
                val code = c.responseCode
                val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() } ?: ""
                return HueResponse(code, text, c.headerFields.filterKeys { it != null })
            } finally {
                c.disconnect()
            }
        }
    }
}
