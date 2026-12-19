package com.suisuisui.launcherx

import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Performs an actual X11 setup handshake against a loopback display.
 *
 * This is deliberately a probe only: it never starts a server and never
 * treats an open TCP port as proof that an X11 server is ready.
 */
object X11DisplayProbe {
    data class Endpoint(val host: String, val port: Int)

    data class Result(
        val ready: Boolean,
        val endpoint: Endpoint?,
        val message: String
    )

    /**
     * Resolves a local DISPLAY value to its TCP endpoint.
     * Supported forms: :0, :0.0, localhost:0, 127.0.0.1:0.
     * Remote hosts are rejected to keep the launcher session local.
     */
    fun resolve(display: String): Endpoint? {
        val match = Regex("^(?:(localhost|127\\.0\\.0\\.1))?:(\\d+)(?:\\.\\d+)?$")
            .matchEntire(display.trim()) ?: return null
        val displayNumber = match.groupValues[2].toIntOrNull() ?: return null
        if (displayNumber !in 0..59535) return null
        return Endpoint("127.0.0.1", 6000 + displayNumber)
    }

    fun probe(display: String, timeoutMs: Int = 700): Result {
        val endpoint = resolve(display)
            ?: return Result(false, null, "DISPLAY tidak valid atau bukan endpoint lokal.")
        return probeEndpoint(endpoint, timeoutMs)
    }

    /** Visible for deterministic local-server tests. */
    internal fun probeEndpoint(endpoint: Endpoint, timeoutMs: Int = 700): Result {
        if (endpoint.host != "127.0.0.1" || endpoint.port !in 1..65535) {
            return Result(false, endpoint, "Endpoint harus loopback lokal dengan port yang valid.")
        }

        return try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs.coerceIn(100, 5000))
                socket.soTimeout = timeoutMs.coerceIn(100, 5000)

                // X11 connection setup: little-endian, protocol 11.0,
                // and no authorization data. No game data is sent.
                val request = byteArrayOf(
                    'l'.code.toByte(),
                    0, // pad
                    11, 0, // protocol major/minor
                    0, 0, // authorization protocol name length
                    0, 0, // authorization data length
                    0, 0 // padding
                )
                socket.getOutputStream().apply {
                    write(request)
                    flush()
                }

                val input = socket.getInputStream()
                val status = input.read()
                when (status) {
                    1 -> {
                        val tail = ByteArray(7)
                        readFully(input, tail)
                        val major = unsignedShortLE(tail, 1)
                        val minor = unsignedShortLE(tail, 3)
                        val extraLength = unsignedShortLE(tail, 5) * 4
                        if (major != 11) {
                            Result(false, endpoint, "Server memakai versi protokol X11 yang tidak didukung: $major.$minor.")
                        } else {
                            // Consume the bounded setup payload so a truncated
                            // or malformed server response is not reported ready.
                            if (extraLength > 0) {
                                val extra = ByteArray(extraLength)
                                readFully(input, extra)
                            }
                            Result(true, endpoint, "Handshake X11 berhasil (protokol $major.$minor).")
                        }
                    }
                    0 -> Result(false, endpoint, "Server menolak handshake X11; mungkin memerlukan autentikasi.")
                    2 -> Result(false, endpoint, "Server meminta autentikasi X11; launcher belum menyediakan cookie.")
                    -1 -> Result(false, endpoint, "Server menutup koneksi sebelum handshake X11.")
                    else -> Result(false, endpoint, "Respons awal server X11 tidak dikenal.")
                }
            }
        } catch (error: IOException) {
            Result(false, endpoint, error.message ?: "Tidak dapat terhubung ke server X11 lokal.")
        } catch (error: SecurityException) {
            Result(false, endpoint, "Android menolak koneksi ke endpoint display lokal.")
        }
    }

    private fun readFully(input: java.io.InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) throw EOFException("Respons handshake X11 terpotong.")
            offset += count
        }
    }

    private fun unsignedShortLE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8)
}
