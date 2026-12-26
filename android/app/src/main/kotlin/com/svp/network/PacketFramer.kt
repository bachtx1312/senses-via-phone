package com.svp.network

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

object PacketType {
    const val AUDIO: Byte     = 0x01
    const val CONTROL: Byte   = 0x02
    const val HEARTBEAT: Byte = 0x03
    const val VIDEO: Byte     = 0x04
}

object ControlCmd {
    const val REQUEST_IDR: Byte = 0x01
}

object VideoFlags {
    const val NONE: Int     = 0x00
    const val KEYFRAME: Int = 0x01
    const val CONFIG: Int   = 0x02
}

/**
 * Builds and writes framed v2 packets per the SVP wire protocol.
 *
 * Layout (24 + N bytes):
 *   magic(2) ver(1) type(1) seq(4 LE) timestamp_µs(8 LE) length(4 LE) payload(N) crc32(4 LE)
 */
class PacketFramer {
    companion object {
        const val VERSION: Byte = 0x02
        const val HEADER_LEN = 20
        const val VIDEO_SUBHEADER_LEN = 4
        const val MAX_PAYLOAD_LEN = 4 * 1024 * 1024
    }

    private val crc = CRC32()
    private val streamStartUs = System.nanoTime() / 1_000L

    fun writeAudio(out: OutputStream, seq: Int, opusData: ByteArray) =
        write(out, PacketType.AUDIO, seq, opusData, null)

    fun writeHeartbeat(out: OutputStream, seq: Int) =
        write(out, PacketType.HEARTBEAT, seq, ByteArray(0), null)

    fun writeVideo(
        out: OutputStream,
        seq: Int,
        flags: Int,
        rotationQuarters: Int,
        nalData: ByteArray,
    ) {
        val sub = byteArrayOf(
            (flags and 0xFF).toByte(),
            (rotationQuarters and 0x03).toByte(),
            0,
            0,
        )
        write(out, PacketType.VIDEO, seq, nalData, sub)
    }

    private fun write(
        out: OutputStream,
        type: Byte,
        seq: Int,
        payload: ByteArray,
        prefix: ByteArray?,
    ) {
        val prefixLen = prefix?.size ?: 0
        val payloadLen = prefixLen + payload.size
        require(payloadLen <= MAX_PAYLOAD_LEN) {
            "Payload length $payloadLen exceeds max $MAX_PAYLOAD_LEN"
        }

        val tsUs = System.nanoTime() / 1_000L - streamStartUs
        val totalLen = HEADER_LEN + payloadLen + 4

        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x53.toByte())       // 'S'
        buf.put(0x56.toByte())       // 'V'
        buf.put(VERSION)
        buf.put(type)
        buf.putInt(seq)
        buf.putLong(tsUs)
        buf.putInt(payloadLen)
        if (prefix != null) buf.put(prefix)
        buf.put(payload)

        crc.reset()
        crc.update(buf.array(), 0, HEADER_LEN + payloadLen)
        buf.putInt(crc.value.toInt())

        out.write(buf.array())
        out.flush()
    }
}
