package app.beatbridge.devices.hue

import org.bouncycastle.tls.BasicTlsPSKIdentity
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DTLSClientProtocol
import org.bouncycastle.tls.DTLSTransport
import org.bouncycastle.tls.PSKTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.UDPTransport
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.security.SecureRandom

/**
 * The Entertainment stream's DTLS 1.2 link: pre-shared key TLS_PSK_WITH_AES_128_GCM_SHA256,
 * identity = hue-application-id, key = the clientkey from pairing (hex), to the bridge's UDP
 * port 2100. BouncyCastle's lightweight TLS API, so it works the same on Android and the desktop.
 */
internal object HueDtls {
    fun connect(host: String, port: Int, identity: String, pskHex: String, timeoutMs: Int = 5000): Pair<DatagramSocket, DTLSTransport> {
        val psk = hex(pskHex)
        val socket = DatagramSocket()
        try {
            socket.connect(InetSocketAddress(host, port))
            val crypto = BcTlsCrypto(SecureRandom())
            val client = object : PSKTlsClient(crypto, BasicTlsPSKIdentity(identity, psk)) {
                override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.DTLSv12.only()
                override fun getSupportedCipherSuites(): IntArray = intArrayOf(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256)
                override fun getHandshakeTimeoutMillis(): Int = timeoutMs
            }
            val transport = DTLSClientProtocol().connect(client, UDPTransport(socket, 1400))
            return socket to transport
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    fun hex(s: String): ByteArray {
        val t = s.trim()
        require(t.length % 2 == 0 && t.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "clientkey must be hex" }
        return ByteArray(t.length / 2) { ((Character.digit(t[it * 2], 16) shl 4) or Character.digit(t[it * 2 + 1], 16)).toByte() }
    }
}
