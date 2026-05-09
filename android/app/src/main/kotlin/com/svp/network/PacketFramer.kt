package com.svp.network

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

object PacketType {
    const val AUDIO: Byte     = 0x01
    const val CONTROL: Byte   = 0x02
    const val HEARTBEAT: Byte = 0x03
}

/**
 * Builds and writes framed packets per the SVP wire protocol.
 *
 * Layout (22 + N bytes):
 *   magic(2) ver(1) type(1) seq(4 LE) timestamp_µs(8 LE) length(2 LE) payload(N) crc32(4 LE)
 */
class PacketFramer {
    private val crc = CRC32()
    private val streamStartUs = System.nanoTime() / 1_000L

    fun writeAudio(out: OutputStream, seq: Int, opusData: ByteArray) =
        write(out, PacketType.AUDIO, seq, opusData)

    fun writeHeartbeat(out: OutputStream, seq: Int) =
        write(out, PacketType.HEARTBEAT, seq, ByteArray(0))

    private fun write(out: OutputStream, type: Byte, seq: Int, payload: ByteArray) {
        val tsUs = System.nanoTime() / 1_000L - streamStartUs
        val headerLen = 18                            // magic(2)+ver(1)+type(1)+seq(4)+ts(8)+len(2)
        val totalLen  = headerLen + payload.size + 4  // +4 CRC

        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x53.toByte())       // 'S'
        buf.put(0x56.toByte())       // 'V'
        buf.put(0x01.toByte())       // version
        buf.put(type)
        buf.putInt(seq)
        buf.putLong(tsUs)
        buf.putShort(payload.size.toShort())
        buf.put(payload)

        crc.reset()
        crc.update(buf.array(), 0, headerLen + payload.size)
        buf.putInt(crc.value.toInt())

        out.write(buf.array())
        out.flush()
    }
}
