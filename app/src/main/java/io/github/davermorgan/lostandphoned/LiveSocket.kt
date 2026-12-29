package io.github.davermorgan.lostandphoned

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * A small WebSocket client (RFC 6455), because Android doesn't include one.
 * It only does what the alert listener needs: receive text, and check the line is alive.
 */
class LiveSocket(private val server: String, private val path: String, private val token: String) {

    class Refused(val code: Int) : IOException("Server answered $code")

    /** When anything last arrived, by [System.nanoTime]. */
    @Volatile var heardAt = 0L; private set
    @Volatile private var socket: Socket? = null
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private val random = SecureRandom()

    fun open() {
        val uri = URI(server)
        val tls = uri.scheme == "https"
        val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
        val plain = Socket()
        socket = plain
        plain.connect(InetSocketAddress(uri.host, port), 15_000)
        plain.soTimeout = 20_000
        plain.keepAlive = true
        val s: Socket = if (!tls) plain else {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, uri.host, port, true) as SSLSocket
            socket = ssl
            ssl.startHandshake()
            // Unlike HttpsURLConnection, a raw socket doesn't check the name on the certificate.
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(uri.host, ssl.session)) {
                ssl.close()
                throw IOException("Certificate doesn't match the server")
            }
            ssl
        }
        input = DataInputStream(s.getInputStream().buffered())
        output = s.getOutputStream()

        val key = base64(ByteArray(16).also { random.nextBytes(it) })
        val host = if (uri.port > 0) "${uri.host}:${uri.port}" else uri.host
        output.write(
            ("GET $path HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n" +
                "Sec-WebSocket-Protocol: lp\r\nAuthorization: Bearer $token\r\n\r\n").toByteArray(Charsets.US_ASCII)
        )
        output.flush()

        val status = line(input).split(" ").getOrNull(1)?.toIntOrNull() ?: 0
        var accept = ""
        while (true) {
            val l = line(input)
            if (l.isEmpty()) break
            if (l.startsWith("sec-websocket-accept:", ignoreCase = true)) accept = l.substringAfter(':').trim()
        }
        if (status != 101) {
            s.close()
            throw Refused(status)
        }
        val want = MessageDigest.getInstance("SHA-1").digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray(Charsets.US_ASCII))
        if (accept != base64(want)) {
            s.close()
            throw IOException("Not a WebSocket server")
        }
        s.soTimeout = 0 // sleep until something arrives, so the phone can too
        heardAt = System.nanoTime()
    }

    /** Blocks, passing on each message, until the connection ends. */
    fun listen(onText: (String) -> Unit) {
        var message = ByteArray(0)
        while (true) {
            val b0 = input.readUnsignedByte()
            val b1 = input.readUnsignedByte()
            val length = when (val n = b1 and 0x7f) {
                126 -> input.readUnsignedShort().toLong()
                127 -> input.readLong()
                else -> n.toLong()
            }
            if (b1 and 0x80 != 0 || length < 0 || length + message.size > 2_000_000) throw IOException("Bad frame")
            val data = ByteArray(length.toInt())
            input.readFully(data)
            heardAt = System.nanoTime()
            when (b0 and 0x0f) {
                0, 1 -> {
                    message += data
                    if (b0 and 0x80 != 0) {
                        val text = String(message, Charsets.UTF_8)
                        message = ByteArray(0)
                        if (text != "pong") onText(text)
                    }
                }
                8 -> return
                9 -> send(10, data)
            }
        }
    }

    fun ping() = send(1, "ping".toByteArray())

    @Synchronized
    private fun send(op: Int, data: ByteArray) {
        require(data.size < 126)
        val mask = ByteArray(4).also { random.nextBytes(it) }
        val frame = ByteArray(6 + data.size)
        frame[0] = (0x80 or op).toByte()
        frame[1] = (0x80 or data.size).toByte()
        mask.copyInto(frame, 2)
        for (i in data.indices) frame[6 + i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        output.write(frame)
        output.flush()
    }

    fun close() {
        try {
            socket?.close()
        } catch (e: IOException) {
            // Already closed.
        }
    }

    private fun line(s: InputStream): String {
        val b = StringBuilder()
        while (b.length < 8192) {
            val c = s.read()
            if (c < 0) throw EOFException()
            if (c == '\n'.code) return b.toString().trimEnd('\r')
            b.append(c.toChar())
        }
        throw IOException("Header too long")
    }

    /** java.util.Base64 needs Android 8. */
    private fun base64(b: ByteArray): String {
        val abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = StringBuilder()
        for (i in b.indices step 3) {
            val n = ((b[i].toInt() and 255) shl 16) or
                ((if (i + 1 < b.size) b[i + 1].toInt() and 255 else 0) shl 8) or
                (if (i + 2 < b.size) b[i + 2].toInt() and 255 else 0)
            out.append(abc[n shr 18 and 63]).append(abc[n shr 12 and 63])
                .append(if (i + 1 < b.size) abc[n shr 6 and 63] else '=').append(if (i + 2 < b.size) abc[n and 63] else '=')
        }
        return out.toString()
    }
}
