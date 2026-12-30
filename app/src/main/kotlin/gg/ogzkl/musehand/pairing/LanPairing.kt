package gg.ogzkl.musehand.pairing

import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.tls.HeldCertificate
import okhttp3.tls.HandshakeCertificates

internal object LanPairing {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun pin(cert: X509Certificate) = hex(MessageDigest.getInstance("SHA-256").digest(cert.encoded)).take(32)
    fun address() = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
        .sortedByDescending { it.name.startsWith("wlan") }
        .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }

    fun parse(text: String): List<String> {
        val parts = text.split(':')
        require(parts.size == 5 && parts[0] == "MH1")
        val ip = parts[1].split('.')
        require(ip.size == 4 && ip.all { it.length in 1..3 && it.toIntOrNull() in 0..255 && it.toInt().toString()==it })
        require(InetAddress.getByAddress(ip.map { it.toInt().toByte() }.toByteArray()).isSiteLocalAddress)
        require(parts[2].toInt() in 1024..65535 && parts.drop(3).all { it.matches(Regex("[a-f0-9]{32}")) })
        return parts
    }

    suspend fun host(bind: InetAddress, show: (String) -> Unit,
                     serve: suspend (InputStream, OutputStream) -> Unit) = withContext(Dispatchers.IO) {
        val cert = HeldCertificate.Builder().commonName("MuseHand").duration(5, TimeUnit.MINUTES).build()
        val key = hex(ByteArray(16).also(SecureRandom()::nextBytes))
        val factory = HandshakeCertificates.Builder().heldCertificate(cert).build().sslContext().serverSocketFactory
        factory.createServerSocket(0, 1, bind).use { listener ->
            listener.soTimeout = 1000
            show("MH1:" + bind.hostAddress + ":" + listener.localPort + ":" + pin(cert.certificate) + ":" + key)
            try {
                while (true) {
                    ensureActive()
                    val socket = try { listener.accept() as SSLSocket } catch (_: SocketTimeoutException) { continue }
                    socket.use { s ->
                        s.soTimeout = 5000
                        val proof = ByteArray(32)
                        val ok = runCatching {
                            s.startHandshake()
                            DataInputStream(s.inputStream).readFully(proof)
                            MessageDigest.isEqual(proof, key.toByteArray())
                        }.getOrDefault(false)
                        if (ok) {
                            listener.close()
                            show("")
                            s.soTimeout = 120000
                            connected(s) { serve(s.inputStream,s.outputStream) }
                            return@withContext
                        }
                    }
                }
            } finally { show("") }
        }
    }

    private suspend fun connected(s: Socket, work: suspend () -> Unit) = coroutineScope {
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { runCatching { s.close() } }
        }
        try { work() } finally { closer.cancel() }
    }

    suspend fun join(text: String, ready: suspend (SSLSocket) -> Unit) = withContext(Dispatchers.IO) {
        val parts = parse(text)
        dial(InetSocketAddress(parts[1],parts[2].toInt()),parts[3],parts[4],ready)
    }

    internal suspend fun dial(endpoint: InetSocketAddress, expectedPin: String, proof: String,
                              ready: suspend (SSLSocket) -> Unit) = withContext(Dispatchers.IO) {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) { throw CertificateException() }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.size != 1 || pin(chain[0]) != expectedPin) throw CertificateException()
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        (tls.socketFactory.createSocket() as SSLSocket).use { socket ->
            connected(socket) {
                socket.connect(endpoint,6000)
                socket.soTimeout = 8000
                socket.startHandshake()
                socket.outputStream.write(proof.toByteArray())
                socket.outputStream.flush()
                check(DataInputStream(socket.inputStream).readInt()==0x4d443031)
                socket.soTimeout = 120000
                ready(socket)
            }
        }
    }
}

internal class LanBridge {
    private val outgoing = Channel<Pair<ByteArray,Int>>(32)
    fun forward(data: ByteArray, mtu: Int) = data.size in 1..8192 &&
        outgoing.trySend(data.copyOf() to (mtu-3).coerceIn(20,160)).isSuccess
    suspend fun run(socket: Socket, notify: (ByteArray) -> Unit): Boolean = coroutineScope {
        val reader = DataInputStream(socket.getInputStream())
        val writer = DataOutputStream(socket.getOutputStream())
        writer.writeShort(0)
        writer.flush()
        val sender = launch(Dispatchers.IO) {
            try {
                for ((data, limit) in outgoing) {
                    writer.writeShort(data.size)
                    writer.writeShort(limit)
                    writer.write(data)
                    writer.flush()
                }
            } finally { socket.close() }
        }
        try {
            var size = reader.readUnsignedShort()
            while (size != 0 && size != 65535) {
                require(size in 1..160)
                notify(ByteArray(size).also { reader.readFully(it) })
                size = reader.readUnsignedShort()
            }
            size == 0
        } finally { sender.cancel() }
    }
}
