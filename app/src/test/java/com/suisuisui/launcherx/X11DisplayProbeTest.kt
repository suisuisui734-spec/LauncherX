package com.suisuisui.launcherx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

class X11DisplayProbeTest {
    @Test
    fun resolvesOnlyLoopbackDisplayForms() {
        assertEquals(X11DisplayProbe.Endpoint("127.0.0.1", 6000), X11DisplayProbe.resolve(":0"))
        assertEquals(X11DisplayProbe.Endpoint("127.0.0.1", 6001), X11DisplayProbe.resolve("localhost:1.0"))
        assertEquals(X11DisplayProbe.Endpoint("127.0.0.1", 6002), X11DisplayProbe.resolve("127.0.0.1:2"))
        assertEquals(null, X11DisplayProbe.resolve("192.168.1.10:0"))
        assertEquals(null, X11DisplayProbe.resolve("localhost:99999"))
        assertEquals(null, X11DisplayProbe.resolve("not-a-display"))
    }

    @Test
    fun requiresSuccessfulX11SetupHandshake() {
        val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val worker = thread(start = true) {
            server.accept().use { client ->
                val request = ByteArray(12)
                var offset = 0
                while (offset < request.size) {
                    val count = client.getInputStream().read(request, offset, request.size - offset)
                    if (count < 0) return@use
                    offset += count
                }
                assertEquals('l'.code.toByte(), request[0])
                assertEquals(11.toByte(), request[1])
                // SetupSuccess: reserved, protocol 11.0, no extra setup bytes.
                client.getOutputStream().write(byteArrayOf(1, 0, 11, 0, 0, 0, 0, 0))
                client.getOutputStream().flush()
            }
            server.close()
        }

        val result = X11DisplayProbe.probeEndpoint(
            X11DisplayProbe.Endpoint("127.0.0.1", server.localPort),
            1500
        )
        worker.join(2000)
        assertNotNull(result.endpoint)
        assertTrue(result.ready)
        assertTrue(result.message.contains("Handshake X11 berhasil"))
    }

    @Test
    fun rejectsAnOpenPortThatIsNotAnX11Server() {
        val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val worker = thread(start = true) {
            server.accept().use { client ->
                client.getInputStream().read(ByteArray(12))
                // SetupFailed.
                client.getOutputStream().write(byteArrayOf(0, 0, 11, 0, 0, 0, 0, 0))
                client.getOutputStream().flush()
            }
            server.close()
        }

        val result = X11DisplayProbe.probeEndpoint(
            X11DisplayProbe.Endpoint("127.0.0.1", server.localPort),
            1500
        )
        worker.join(2000)
        assertFalse(result.ready)
        assertTrue(result.message.contains("menolak handshake"))
    }
}
