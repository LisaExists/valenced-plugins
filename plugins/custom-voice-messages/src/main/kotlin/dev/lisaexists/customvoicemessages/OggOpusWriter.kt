package dev.lisaexists.customvoicemessages

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

/**
 * Fast RFC 7845 Ogg page writer for mono Opus streams (mapping family 0).
 *
 * Uses a 256-entry Ogg CRC-32 lookup table and batches multiple Opus audio packets
 * into each Ogg page (up to ~1 second / 50 packets or 255 lacing segments) to minimize
 * container overhead and per-packet heap allocations.
 */
internal class OggOpusWriter(file: File) : Closeable {
    private val output = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
    private val serial = SecureRandom().nextInt()
    private var pageSequence = 0

    private val pageHeader = ByteArray(27 + MAX_LACING_SEGMENTS)
    private val payloadBuffer = ByteArray(MAX_PAGE_PAYLOAD)
    private var pendingLacingCount = 0
    private var pendingPayloadSize = 0
    private var pendingPackets = 0
    private var pendingGranule = 0L
    private var eosWritten = false

    fun writeHeaders(preSkip: Int) {
        val head = ByteArray(19)
        val signature = "OpusHead".toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(signature, 0, head, 0, signature.size)
        head[8] = 1 // OpusHead version
        head[9] = 1 // mono
        putShortLe(head, 10, preSkip)
        putIntLe(head, 12, 48_000) // original input sample rate, informational
        putShortLe(head, 16, 0) // output gain in Q7.8 dB
        head[18] = 0 // mapping family 0 (one or two channels)
        writeSinglePacketPage(head, head.size, granulePosition = 0L, flags = FLAG_BOS)

        val vendor = "Custom Voice Messages / Concentus 1.0.2".toByteArray(StandardCharsets.UTF_8)
        val tags = ByteArray(8 + 4 + vendor.size + 4)
        System.arraycopy("OpusTags".toByteArray(StandardCharsets.US_ASCII), 0, tags, 0, 8)
        putIntLe(tags, 8, vendor.size)
        System.arraycopy(vendor, 0, tags, 12, vendor.size)
        putIntLe(tags, 12 + vendor.size, 0) // zero user comments
        writeSinglePacketPage(tags, tags.size, granulePosition = 0L, flags = 0)
    }

    fun writeAudioPacket(packet: ByteArray, length: Int, granulePosition: Long, isLast: Boolean) {
        require(length > 0 && length <= packet.size) { "An Ogg Opus audio packet cannot be empty." }
        require(length <= MAX_PAGE_PAYLOAD) { "Ogg Opus packet is too large to fit in a page." }

        val segmentsNeeded = (length / 255) + 1
        if (pendingPackets > 0 && (
                pendingPackets >= MAX_PACKETS_PER_PAGE ||
                pendingLacingCount + segmentsNeeded > MAX_LACING_SEGMENTS ||
                pendingPayloadSize + length > MAX_PAGE_PAYLOAD
            )
        ) {
            flushPendingPage(flags = 0)
        }

        var remaining = length
        while (remaining >= 255) {
            pageHeader[27 + pendingLacingCount] = 255.toByte()
            pendingLacingCount++
            remaining -= 255
        }
        // The terminating lacing value (< 255) is required even when length is a multiple of 255.
        pageHeader[27 + pendingLacingCount] = remaining.toByte()
        pendingLacingCount++

        System.arraycopy(packet, 0, payloadBuffer, pendingPayloadSize, length)
        pendingPayloadSize += length
        pendingGranule = granulePosition
        pendingPackets++

        if (isLast) {
            flushPendingPage(flags = FLAG_EOS)
            eosWritten = true
        }
    }

    private fun writeSinglePacketPage(packet: ByteArray, length: Int, granulePosition: Long, flags: Int) {
        check(pendingPackets == 0) { "Cannot write a header page while audio packets are buffered." }
        var remaining = length
        while (remaining >= 255) {
            pageHeader[27 + pendingLacingCount] = 255.toByte()
            pendingLacingCount++
            remaining -= 255
        }
        pageHeader[27 + pendingLacingCount] = remaining.toByte()
        pendingLacingCount++
        System.arraycopy(packet, 0, payloadBuffer, 0, length)
        pendingPayloadSize = length
        pendingGranule = granulePosition
        pendingPackets = 1
        flushPendingPage(flags)
    }

    private fun flushPendingPage(flags: Int) {
        if (pendingPackets == 0) return
        val headerSize = 27 + pendingLacingCount
        pageHeader[0] = 'O'.code.toByte()
        pageHeader[1] = 'g'.code.toByte()
        pageHeader[2] = 'g'.code.toByte()
        pageHeader[3] = 'S'.code.toByte()
        pageHeader[4] = 0 // Ogg bitstream version
        pageHeader[5] = flags.toByte()
        putLongLe(pageHeader, 6, pendingGranule)
        putIntLe(pageHeader, 14, serial)
        putIntLe(pageHeader, 18, pageSequence)
        putIntLe(pageHeader, 22, 0) // checksum must be zero during CRC calculation
        pageHeader[26] = pendingLacingCount.toByte()

        var crc = updateCrc(0, pageHeader, headerSize)
        crc = updateCrc(crc, payloadBuffer, pendingPayloadSize)
        putIntLe(pageHeader, 22, crc)

        output.write(pageHeader, 0, headerSize)
        output.write(payloadBuffer, 0, pendingPayloadSize)

        pageSequence += 1
        pendingLacingCount = 0
        pendingPayloadSize = 0
        pendingPackets = 0
    }

    override fun close() {
        if (pendingPackets > 0) {
            flushPendingPage(flags = if (eosWritten) 0 else FLAG_EOS)
        }
        output.flush()
        output.close()
    }

    private fun updateCrc(initial: Int, bytes: ByteArray, length: Int): Int {
        var crc = initial
        for (i in 0 until length) {
            val b = bytes[i].toInt() and 0xff
            crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor b) and 0xff]
        }
        return crc
    }

    private fun putShortLe(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = (value and 0xff).toByte()
        buffer[offset + 1] = ((value ushr 8) and 0xff).toByte()
    }

    private fun putIntLe(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = (value and 0xff).toByte()
        buffer[offset + 1] = ((value ushr 8) and 0xff).toByte()
        buffer[offset + 2] = ((value ushr 16) and 0xff).toByte()
        buffer[offset + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun putLongLe(buffer: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) buffer[offset + i] = ((value ushr (8 * i)) and 0xffL).toByte()
    }

    private companion object {
        const val FLAG_BOS = 0x02
        const val FLAG_EOS = 0x04
        const val MAX_LACING_SEGMENTS = 255
        const val MAX_PAGE_PAYLOAD = 65_025
        const val MAX_PACKETS_PER_PAGE = 50 // ~1 second of 20 ms Opus packets per page

        val CRC_TABLE = IntArray(256) { index ->
            var r = index shl 24
            repeat(8) {
                r = if (r < 0) (r shl 1) xor 0x04c11db7 else r shl 1
            }
            r
        }
    }
}
