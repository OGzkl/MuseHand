package gg.ogzkl.musehand.pairing

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Assert.*

class PairingTransportDeviceTest {
    @Test fun offlineCameraFrame() {
        val payload = "MH1:192.168.1.1:4000:" + "01".repeat(16) + ":" + "10".repeat(16)
        val qr = com.google.zxing.qrcode.QRCodeWriter().encode(payload,com.google.zxing.BarcodeFormat.QR_CODE,480,480)
        val pixels = ByteArray(480*480) { if(qr[it%480,it/480]) 0 else -1 }
        val decoded = gg.ogzkl.musehand.ui.QrDecoder().decode(java.nio.ByteBuffer.wrap(pixels),480,480,480)
        assertArrayEquals(payload.toByteArray(),decoded)
    }

    @Test fun invalidInvites() {
        val key = "ab".repeat(16)
        for (ip in listOf("127.0.0.1","8.8.8.8","host.local","10.0.0.256","010.0.0.1")) {
            assertTrue(runCatching { LanPairing.parse("MH1:$ip:5500:$key:$key") }.isFailure)
        }
        assertEquals("192.168.1.1",LanPairing.parse("MH1:192.168.1.1:5500:$key:$key")[1])
    }

    @Test fun secureRelayAndBadCredentials() = runBlocking {
        withTimeout(25000) {
            val invite = CompletableDeferred<String>()
            val ip = InetAddress.getByName("127.0.0.1")
            suspend fun connect(code: String, ready: suspend (javax.net.ssl.SSLSocket) -> Unit) {
                val parts = code.split(':')
                LanPairing.dial(java.net.InetSocketAddress(ip, parts[2].toInt()),parts[3],parts[4],ready)
            }
            val host = launch {
                LanPairing.host(ip,{ if(it.isNotEmpty()) invite.complete(it) }) { input,output ->
                    val out = DataOutputStream(output)
                    out.writeInt(0x4d443031)
                    out.flush()
                    val reader = DataInputStream(input)
                    assertEquals(0,reader.readUnsignedShort())
                    assertEquals(1,reader.readUnsignedShort())
                    assertEquals(20,reader.readUnsignedShort())
                    assertEquals(42,reader.readUnsignedByte())
                    out.writeShort(1)
                    out.writeByte(23)
                    out.writeShort(0)
                    out.flush()
                }
            }
            val code = invite.await()
            for (index in listOf(3,4)) {
                val bad = code.split(':').toMutableList().apply { set(index,"00".repeat(16)) }.joinToString(":")
                var accepted = false
                assertTrue(runCatching { connect(bad) { accepted = true } }.isFailure)
                assertFalse(accepted)
            }
            connect(code) {
                val relay = LanBridge()
                assertTrue(relay.forward(byteArrayOf(42),23))
                assertFalse(relay.forward(ByteArray(8193),23))
                var received = false
                assertTrue(relay.run(it) { packet -> received = packet.contentEquals(byteArrayOf(23)) })
                assertTrue(received)
            }
            host.join()
        }
    }
}
