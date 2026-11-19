package com.opendive.app

/**
 * Lightweight, zero-overhead MPEG-TS demuxer for H.264 video (PID 0x0100).
 * Detects Wi-Fi packet loss via Continuity Counter, parses 90kHz PES PTS,
 * and emits complete Annex-B H.264 access units immediately upon PES_packet_length
 * completion or trailing H.264 AUD (00 00 00 01 09 F0), with next-PUSI fallback.
 */
class TsDemuxer(
    private val videoPid: Int = 0x0100,
    private val onAccessUnit: (data: ByteArray, length: Int, isKeyFrame: Boolean, ptsUs: Long) -> Unit,
    private val onPacketLoss: () -> Unit
) {
    private var frameBuf = ByteArray(512 * 1024)
    private var frameLen = 0
    private var inFrame = false
    private var expectedCc = -1
    private var expectedFrameBytes = 0
    private var currentPtsUs = -1L

    var totalPackets: Long = 0
        private set
    var lostPackets: Long = 0
        private set

    fun reset() {
        frameLen = 0
        inFrame = false
        expectedCc = -1
        expectedFrameBytes = 0
        currentPtsUs = -1L
        totalPackets = 0
        lostPackets = 0
    }

    fun feedDatagram(buf: ByteArray, length: Int) {
        var off = 0
        while (off + 188 <= length) {
            if (buf[off] == 0x47.toByte()) {
                processTsPacket(buf, off)
                off += 188
            } else {
                // Resync if needed
                off++
            }
        }
    }

    private fun processTsPacket(pkt: ByteArray, off: Int) {
        totalPackets++
        val b1 = pkt[off + 1].toInt() and 0xFF
        val b2 = pkt[off + 2].toInt() and 0xFF
        val pid = ((b1 and 0x1F) shl 8) or b2
        if (pid != videoPid) return

        val pusi = (b1 and 0x40) != 0
        val b3 = pkt[off + 3].toInt() and 0xFF
        val afc = (b3 ushr 4) and 0x03
        val cc = b3 and 0x0F

        val hasPayload = (afc == 1 || afc == 3)
        if (!hasPayload) return

        if (expectedCc >= 0 && cc != expectedCc) {
            lostPackets++
            frameLen = 0
            inFrame = false
            expectedFrameBytes = 0
            currentPtsUs = -1L
            expectedCc = (cc + 1) and 0x0F
            onPacketLoss()
            if (!pusi) return
        } else {
            expectedCc = (cc + 1) and 0x0F
        }

        var payloadOff = off + 4
        if (afc == 3) {
            val afLen = pkt[off + 4].toInt() and 0xFF
            payloadOff = off + 5 + afLen
        }
        val pktEnd = off + 188
        if (payloadOff >= pktEnd) return

        if (pusi) {
            if (inFrame && frameLen > 0) {
                emitCurrentFrame()
            }
            frameLen = 0
            inFrame = true
            expectedFrameBytes = 0
            currentPtsUs = -1L

            // Strip PES header if present (00 00 01 E0 ...)
            if (payloadOff + 9 <= pktEnd &&
                pkt[payloadOff] == 0x00.toByte() &&
                pkt[payloadOff + 1] == 0x00.toByte() &&
                pkt[payloadOff + 2] == 0x01.toByte() &&
                (pkt[payloadOff + 3].toInt() and 0xF0) == 0xE0
            ) {
                val pesLen = ((pkt[payloadOff + 4].toInt() and 0xFF) shl 8) or
                    (pkt[payloadOff + 5].toInt() and 0xFF)
                val ptsDtsFlags = pkt[payloadOff + 7].toInt() and 0xFF
                val pesHdrDataLen = pkt[payloadOff + 8].toInt() and 0xFF
                expectedFrameBytes = if (pesLen > 0) {
                    (pesLen - (3 + pesHdrDataLen)).coerceAtLeast(0)
                } else {
                    0
                }
                if ((ptsDtsFlags and 0x80) != 0 &&
                    pesHdrDataLen >= 5 &&
                    payloadOff + 14 <= pktEnd
                ) {
                    val p0 = pkt[payloadOff + 9].toLong() and 0xFFL
                    val p1 = pkt[payloadOff + 10].toLong() and 0xFFL
                    val p2 = pkt[payloadOff + 11].toLong() and 0xFFL
                    val p3 = pkt[payloadOff + 12].toLong() and 0xFFL
                    val p4 = pkt[payloadOff + 13].toLong() and 0xFFL
                    val pts90k = (((p0 ushr 1) and 0x07L) shl 30) or
                        (p1 shl 22) or
                        (((p2 ushr 1) and 0x7FL) shl 15) or
                        (p3 shl 7) or
                        ((p4 ushr 1) and 0x7FL)
                    currentPtsUs = (pts90k * 1000L) / 90L
                }
                payloadOff += 9 + pesHdrDataLen
            }
        }

        if (!inFrame || payloadOff >= pktEnd) return
        val copyLen = pktEnd - payloadOff
        appendToFrame(pkt, payloadOff, copyLen)
        if (!inFrame) return

        if ((expectedFrameBytes > 0 && frameLen >= expectedFrameBytes) || endsWithAud(frameBuf, frameLen)) {
            emitCurrentFrame()
        }
    }

    private fun emitCurrentFrame() {
        if (frameLen > 0) {
            onAccessUnit(frameBuf, frameLen, containsKeyNal(frameBuf, frameLen), currentPtsUs)
        }
        inFrame = false
        frameLen = 0
        expectedFrameBytes = 0
        currentPtsUs = -1L
    }

    private fun appendToFrame(src: ByteArray, srcOff: Int, len: Int) {
        if (frameLen + len > frameBuf.size) {
            val newCap = (frameBuf.size * 2).coerceAtLeast(frameLen + len)
            if (newCap > 2 * 1024 * 1024) {
                frameLen = 0
                inFrame = false
                expectedFrameBytes = 0
                currentPtsUs = -1L
                return
            }
            frameBuf = frameBuf.copyOf(newCap)
        }
        System.arraycopy(src, srcOff, frameBuf, frameLen, len)
        frameLen += len
    }

    companion object {
        private fun endsWithAud(data: ByteArray, len: Int): Boolean {
            if (len < 6) return false
            return data[len - 6] == 0x00.toByte() &&
                data[len - 5] == 0x00.toByte() &&
                data[len - 4] == 0x00.toByte() &&
                data[len - 3] == 0x01.toByte() &&
                data[len - 2] == 0x09.toByte() &&
                data[len - 1] == 0xF0.toByte()
        }

        fun containsKeyNal(data: ByteArray, len: Int): Boolean {
            var i = 0
            while (i + 4 < len) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    val sc = when {
                        data[i + 2] == 1.toByte() -> 3
                        data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                        else -> 0
                    }
                    if (sc > 0 && i + sc < len) {
                        val nalType = data[i + sc].toInt() and 0x1F
                        if (nalType == 5 || nalType == 7) return true
                        i += sc
                    }
                }
                i++
            }
            return false
        }
    }
}
