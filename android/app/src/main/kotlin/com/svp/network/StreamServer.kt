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
    val videoFramesSent: Long = 0L,
    val rttMs: Long = -1L,
)

class StreamServer(private val port: Int = 12_345) {

    private sealed class Outbound {
        data class Heartbeat(val seq: Int) : Outbound()
        data class Audio(val seq: Int, val opusData: ByteArray) : Outbound()
        data class Video(
            val seq: Int,
            val flags: Int,
            val rotationQuarters: Int,
            val nalData: ByteArray,
        ) : Outbound()
    }

    private var serverSocket: ServerSocket? = null

    @Volatile private var activeClient: Socket? = null
    @Volatile private var clientOut: OutputStream? = null
    @Volatile private var running = false

    private val queueLock = Object()
    private val controlQueue = ArrayDeque<Outbound.Heartbeat>()
    private val audioQueue = ArrayDeque<Outbound.Audio>()
    private val videoQueue = ArrayDeque<Outbound.Video>()
    private var dropVideoUntilKeyFrame = false

    private val framer = PacketFramer()
    private val audioSeq = AtomicInteger(0)
    private val videoSeq = AtomicInteger(0)
    private val heartbeatSeq = AtomicInteger(0)

    @Volatile var stats = ServerStats()
        private set

    private val audioPacketsSent = AtomicLong(0)
    private val videoFramesSent = AtomicLong(0)
    private val heartbeatSentAtUs = AtomicLong(-1)

    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onRequestKeyFrame: (() -> Unit)? = null
    var onStatsChanged: ((ServerStats) -> Unit)? = null

    private fun updateStats(newStats: ServerStats) {
        stats = newStats
        onStatsChanged?.invoke(newStats)
    }

    fun start() {
        if (running) return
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
        activeClient = client

        val out = client.getOutputStream()
        synchronized(queueLock) {
            controlQueue.clear()
            audioQueue.clear()
            videoQueue.clear()
            dropVideoUntilKeyFrame = false
        }
        audioPacketsSent.set(0)
        videoFramesSent.set(0)
        clientOut = out
        updateStats(ServerStats(connected = true))
        onConnected?.invoke()
        onRequestKeyFrame?.invoke()

        // Dedicated priority sender thread: control/heartbeat > audio > video.
        val senderThread = thread(isDaemon = true, name = "svp-send") {
            senderLoop(client, out)
        }

        // Heartbeat producer — every 500 ms.
        val heartbeatThread = thread(isDaemon = true, name = "svp-heartbeat") {
            try {
                while (running && !client.isClosed && clientOut === out) {
                    val seq = heartbeatSeq.getAndIncrement()
                    heartbeatSentAtUs.set(System.nanoTime() / 1_000L)
                    synchronized(queueLock) {
                        if (controlQueue.size >= 4) controlQueue.removeFirst()
                        controlQueue.addLast(Outbound.Heartbeat(seq))
                        queueLock.notifyAll()
                    }
                    Thread.sleep(500)
                }
            } catch (_: InterruptedException) {}
        }

        // Read loop: consumes heartbeat echoes (RTT) and control commands (REQUEST_IDR).
        try {
            readLoop(client.getInputStream())
        } catch (_: IOException) {}

        // Clean up
        clientOut = null
        activeClient = null
        synchronized(queueLock) {
            controlQueue.clear()
            audioQueue.clear()
            videoQueue.clear()
            queueLock.notifyAll()
        }
        heartbeatThread.interrupt()
        senderThread.interrupt()
        runCatching { client.close() }
        updateStats(ServerStats())
        onDisconnected?.invoke()
        Log.i(TAG, "Client disconnected")
    }

    private fun senderLoop(client: Socket, out: OutputStream) {
        try {
            while (running && !client.isClosed && clientOut === out) {
                val item: Outbound = synchronized(queueLock) {
                    while (
                        running &&
                        !client.isClosed &&
                        clientOut === out &&
                        controlQueue.isEmpty() &&
                        audioQueue.isEmpty() &&
                        videoQueue.isEmpty()
                    ) {
                        queueLock.wait(250)
                    }
                    if (!running || client.isClosed || clientOut !== out) return
                    when {
                        controlQueue.isNotEmpty() -> controlQueue.removeFirst()
                        audioQueue.isNotEmpty()   -> audioQueue.removeFirst()
                        videoQueue.isNotEmpty()   -> videoQueue.removeFirst()
                        else                      -> return@synchronized null
                    }
                } ?: continue

                when (item) {
                    is Outbound.Heartbeat -> framer.writeHeartbeat(out, item.seq)
                    is Outbound.Audio -> {
                        framer.writeAudio(out, item.seq, item.opusData)
                        updateStats(
                            stats.copy(
                                connected = true,
                                packetsSent = audioPacketsSent.incrementAndGet(),
                            )
                        )
                    }
                    is Outbound.Video -> {
                        framer.writeVideo(
                            out,
                            item.seq,
                            item.flags,
                            item.rotationQuarters,
                            item.nalData,
                        )
                        updateStats(
                            stats.copy(
                                connected = true,
                                videoFramesSent = videoFramesSent.incrementAndGet(),
                            )
                        )
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: IOException) {
            Log.d(TAG, "Sender write error: ${e.message}")
            clientOut = null
            runCatching { client.close() }
        }
    }

    private fun readLoop(inp: InputStream) {
        val hdr = ByteArray(PacketFramer.HEADER_LEN)
        while (running) {
            if (!readFully(inp, hdr, hdr.size)) return

            if (hdr[0] != 0x53.toByte() || hdr[1] != 0x56.toByte()) {
                Log.w(TAG, "Bad magic from client; dropping connection")
                return
            }
            if (hdr[2] != PacketFramer.VERSION) {
                Log.w(TAG, "Unsupported client protocol version ${hdr[2]}")
                return
            }

            val payLen = (hdr[16].toInt() and 0xFF) or
                ((hdr[17].toInt() and 0xFF) shl 8) or
                ((hdr[18].toInt() and 0xFF) shl 16) or
                ((hdr[19].toInt() and 0xFF) shl 24)
            if (payLen < 0 || payLen > PacketFramer.MAX_PAYLOAD_LEN) {
                Log.w(TAG, "Invalid client payload length: $payLen")
                return
            }

            val tail = ByteArray(payLen + 4) // payload + CRC
            if (!readFully(inp, tail, tail.size)) return

            when (hdr[3]) {
                PacketType.HEARTBEAT -> {
                    val sentAt = heartbeatSentAtUs.get()
                    if (sentAt > 0) {
                        val rttMs = (System.nanoTime() / 1_000L - sentAt) / 1_000L
                        updateStats(stats.copy(rttMs = rttMs))
                    }
                }
                PacketType.CONTROL -> {
                    if (payLen >= 1 && tail[0] == ControlCmd.REQUEST_IDR) {
                        Log.d(TAG, "Client requested IDR keyframe")
                        onRequestKeyFrame?.invoke()
                    }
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
        if (clientOut == null) return
        val seq = audioSeq.getAndIncrement()
        synchronized(queueLock) {
            if (audioQueue.size >= MAX_AUDIO_QUEUE) {
                audioQueue.removeFirst()
            }
            audioQueue.addLast(Outbound.Audio(seq, opusData))
            queueLock.notifyAll()
        }
    }

    /** Called from the video encoder thread on every encoded H.264 access unit. */
    fun sendVideoFrame(nalData: ByteArray, flags: Int, rotationQuarters: Int) {
        if (clientOut == null) return
        val isKeyOrConfig = (flags and (VideoFlags.KEYFRAME or VideoFlags.CONFIG)) != 0
        var requestIdr = false

        synchronized(queueLock) {
            if (dropVideoUntilKeyFrame) {
                if (!isKeyOrConfig) return
                dropVideoUntilKeyFrame = false
            }

            if (videoQueue.size >= MAX_VIDEO_QUEUE) {
                if (isKeyOrConfig) {
                    // Replace stale queued video frames with the fresh keyframe/config.
                    videoQueue.clear()
                } else {
                    // Network is congested: drop P-frames until the next IDR to keep latency low.
                    dropVideoUntilKeyFrame = true
                    requestIdr = true
                    return@synchronized
                }
            }

            val seq = videoSeq.getAndIncrement()
            videoQueue.addLast(Outbound.Video(seq, flags, rotationQuarters, nalData))
            queueLock.notifyAll()
        }

        if (requestIdr) {
            onRequestKeyFrame?.invoke()
        }
    }

    fun stop() {
        running = false
        clientOut = null
        synchronized(queueLock) {
            queueLock.notifyAll()
        }
        runCatching { activeClient?.close() }
        runCatching { serverSocket?.close() }
    }

    companion object {
        private const val MAX_AUDIO_QUEUE = 8
        private const val MAX_VIDEO_QUEUE = 3
    }
}
