package com.dreamdisplays.shared.media

/**
 * Pure-Kotlin 4-bit IMA-ADPCM codec for interleaved 16-bit little-endian stereo PCM.
 *
 * Each encoded chunk carries its own 12-byte header (frame count + initial L/R samples + step
 * indices), so chunks are self-contained and a dropped network chunk never corrupts later audio.
 */
object ImaAdpcmCodec {
    private const val HEADER_BYTES = 12

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8,
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
    )

    /** Encodes [byteLength] bytes of stereo S16LE PCM into a self-contained IMA-ADPCM chunk. */
    fun encodeStereoS16LE(pcm: ByteArray, byteLength: Int = pcm.size): ByteArray {
        val frameCount = (byteLength.coerceAtMost(pcm.size) / 4).coerceAtLeast(0)
        if (frameCount == 0) return ByteArray(0)

        val encodedFrames = frameCount - 1
        val out = ByteArray(HEADER_BYTES + encodedFrames)

        var predL = readS16LE(pcm, 0)
        var predR = readS16LE(pcm, 2)
        var idxL = if (frameCount >= 2) initialIndex(kotlin.math.abs(readS16LE(pcm, 4) - predL)) else 0
        var idxR = if (frameCount >= 2) initialIndex(kotlin.math.abs(readS16LE(pcm, 6) - predR)) else 0

        writeI32LE(out, 0, frameCount)
        writeS16LE(out, 4, predL)
        out[6] = idxL.toByte()
        out[7] = 0
        writeS16LE(out, 8, predR)
        out[10] = idxR.toByte()
        out[11] = 0

        for (f in 1 until frameCount) {
            val base = f * 4
            val sL = readS16LE(pcm, base)
            val sR = readS16LE(pcm, base + 2)

            val (nibL, nextPredL, nextIdxL) = encodeSample(sL, predL, idxL)
            predL = nextPredL
            idxL = nextIdxL

            val (nibR, nextPredR, nextIdxR) = encodeSample(sR, predR, idxR)
            predR = nextPredR
            idxR = nextIdxR

            // Low nibble = Left, High nibble = Right
            out[HEADER_BYTES + f - 1] = ((nibL and 0x0F) or ((nibR and 0x0F) shl 4)).toByte()
        }
        return out
    }

    /** Decodes a chunk produced by [encodeStereoS16LE] back to stereo S16LE PCM bytes. */
    fun decodeToStereoS16LE(adpcm: ByteArray): ByteArray {
        if (adpcm.size < HEADER_BYTES) return ByteArray(0)
        val frameCount = readI32LE(adpcm, 0)
        if (frameCount <= 0) return ByteArray(0)
        val maxFramesByData = (adpcm.size - HEADER_BYTES) + 1
        val safeFrames = frameCount.coerceAtMost(maxFramesByData)

        var predL = readS16LE(adpcm, 4)
        var idxL = (adpcm[6].toInt() and 0xFF).coerceIn(0, STEP_TABLE.lastIndex)
        var predR = readS16LE(adpcm, 8)
        var idxR = (adpcm[10].toInt() and 0xFF).coerceIn(0, STEP_TABLE.lastIndex)

        val pcm = ByteArray(safeFrames * 4)
        writeS16LE(pcm, 0, predL)
        writeS16LE(pcm, 2, predR)

        for (f in 1 until safeFrames) {
            val packed = adpcm[HEADER_BYTES + f - 1].toInt() and 0xFF
            val nibL = packed and 0x0F
            val nibR = (packed ushr 4) and 0x0F

            val (nextPredL, nextIdxL) = decodeSample(nibL, predL, idxL)
            predL = nextPredL
            idxL = nextIdxL

            val (nextPredR, nextIdxR) = decodeSample(nibR, predR, idxR)
            predR = nextPredR
            idxR = nextIdxR

            val base = f * 4
            writeS16LE(pcm, base, predL)
            writeS16LE(pcm, base + 2, predR)
        }
        return pcm
    }

    private fun encodeSample(sample: Int, prevPred: Int, prevIndex: Int): Triple<Int, Int, Int> {
        val step = STEP_TABLE[prevIndex]
        var diff = sample - prevPred
        var code = 0
        if (diff < 0) {
            code = 8
            diff = -diff
        }
        var delta = step shr 3
        if (diff >= step) {
            code = code or 4
            diff -= step
            delta += step
        }
        if (diff >= (step shr 1)) {
            code = code or 2
            diff -= step shr 1
            delta += step shr 1
        }
        if (diff >= (step shr 2)) {
            code = code or 1
            delta += step shr 2
        }
        val pred = (if ((code and 8) != 0) prevPred - delta else prevPred + delta).coerceIn(-32768, 32767)
        val idx = (prevIndex + INDEX_TABLE[code]).coerceIn(0, STEP_TABLE.lastIndex)
        return Triple(code, pred, idx)
    }

    private fun decodeSample(code: Int, prevPred: Int, prevIndex: Int): Pair<Int, Int> {
        val step = STEP_TABLE[prevIndex]
        var delta = step shr 3
        if ((code and 4) != 0) delta += step
        if ((code and 2) != 0) delta += step shr 1
        if ((code and 1) != 0) delta += step shr 2
        val pred = (if ((code and 8) != 0) prevPred - delta else prevPred + delta).coerceIn(-32768, 32767)
        val idx = (prevIndex + INDEX_TABLE[code and 0x0F]).coerceIn(0, STEP_TABLE.lastIndex)
        return pred to idx
    }

    private fun initialIndex(firstDelta: Int): Int {
        for (i in STEP_TABLE.indices) {
            if (STEP_TABLE[i] >= firstDelta) return i
        }
        return STEP_TABLE.lastIndex
    }

    private fun readS16LE(b: ByteArray, offset: Int): Int {
        val lo = b[offset].toInt() and 0xFF
        val hi = b[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    private fun writeS16LE(b: ByteArray, offset: Int, value: Int) {
        b[offset] = (value and 0xFF).toByte()
        b[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun readI32LE(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16) or
            ((b[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeI32LE(b: ByteArray, offset: Int, value: Int) {
        b[offset] = (value and 0xFF).toByte()
        b[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        b[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        b[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
