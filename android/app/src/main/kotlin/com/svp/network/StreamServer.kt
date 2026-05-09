package com.svp.network

import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

private const val TAG = "StreamServer"

data class ServerStats(
    val connected: Boolean = false,
    val packetsSent: Long = 0L,
    val rttMs: Long = -1L,
)

class StreamServer(private val port: Int = 12_345) {

    private var serverSocket: ServerSocket? = null

    @Volatile private var clientOut: OutputStream? = null
    @Volatile private var running = false

    private val writeLock = Any()
    private val framer = PacketFramer()
    private val seqCounter = AtomicInteger(0)

    @Volatile var stats = ServerStats()
        private set

    private val packetsSent       = AtomicLong(0)
    private val heartbeatSentAtUs = AtomicLong(-1)

    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    fun start() {
        running = true
        thread(isDaemon = true, name = "svp-accept") {
            try {
                ServerSocket(port).use { srv ->
                    serverSocket = srv
                    Log.i(TAG, "Listening on :$port")
                    while (running && !srv.isClosed) {
                        try {
                            handleClient(srv.accept())
                        } catch (e: IOException) {
                            if (running) {
                                Log.w(TAG, "Accept error: ${e.message}")
                                Thread.sleep(200)
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Server fatal: ${e.message}")
            }
        }
    }

    private fun handleClient(client: Socket) {
        Log.i(TAG, "Client connected")
        client.tcpNoDelay = true

        val out = client.getOutputStream()
        clientOut = out
        stats = ServerStats(connected = true)
        onConnected?.invoke()

        // Heartbeat sender — runs on its own thread while we read below.
        val heartbeatThread = thread(isDaemon = true, name = "svp-heartbeat") {
            try {
                while (running && !client.isClosed) {
                    val seq = seqCounter.getAndIncrement()
                    heartbeatSentAtUs.set(System.nanoTime() / 1_000L)
                    sendPacket { f -> f.writeHeartbeat(out, seq) }
                    Thread.sleep(500)
                }
            } catch (_: InterruptedException) {}
        }

        // Read loop: the ONLY reader on this socket.
        // We consume heartbeat echoes from Linux to measure RTT.
        // Any other incoming byte is discarded; we just need to stay alive until EOF.
        try {
            readLoop(client.getInputStream())
        } catch (_: IOException) {}

        // Clean up
        clientOut = null
        heartbeatThread.interrupt()
        runCatching { client.close() }
        stats = ServerStats()
        onDisconnected?.invoke()
        Log.i(TAG, "Client disconnected")
    }

    private fun readLoop(inp: InputStream) {
        val hdr = ByteArray(18)
        while (running) {
            // Read the 18-byte fixed header
            if (!readFully(inp, hdr, 18)) return

            if (hdr[0] != 0x53.toByte() || hdr[1] != 0x56.toByte()) continue // bad magic, skip

            val payLen = (hdr[16].toInt() and 0xFF) or ((hdr[17].toInt() and 0xFF) shl 8)
            val tail = ByteArray(payLen + 4) // payload + CRC
            if (!readFully(inp, tail, tail.size)) return

            val type = hdr[3]
            if (type == PacketType.HEARTBEAT) {
                val sentAt = heartbeatSentAtUs.get()
                if (sentAt > 0) {
                    val rttMs = (System.nanoTime() / 1_000L - sentAt) / 1_000L
                    stats = stats.copy(rttMs = rttMs)
                }
            }
        }
    }

    /** Reads exactly [len] bytes into [buf]. Returns false on EOF or error. */
    private fun readFully(inp: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = inp.read(buf, off, len - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    /** Called from the audio capture thread on every encoded Opus frame. */
    fun sendFrame(opusData: ByteArray) {
        val out = clientOut ?: return
        val seq = seqCounter.getAndIncrement()
        if (sendPacket { f -> f.writeAudio(out, seq, opusData) }) {
            stats = stats.copy(
                connected    = true,
                packetsSent  = packetsSent.incrementAndGet(),
                rttMs        = stats.rttMs,
            )
        }
    }

    private fun sendPacket(write: (PacketFramer) -> Unit): Boolean {
        val out = clientOut ?: return false
        return try {
            synchronized(writeLock) { write(framer) }
            true
        } catch (e: IOException) {
            clientOut = null
            false
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
    }
}
