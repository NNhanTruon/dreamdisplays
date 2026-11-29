package com.dreamdisplays.shared.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImaAdpcmCodecTest {
    @Test
    fun roundTripSineWavePreservesLengthAndTracksSignal() {
        val frames = 4410 // 100ms at 44.1kHz
        val pcm = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val left = (sin(2.0 * PI * 440.0 * i / 44100.0) * 16000.0).toInt()
            val right = (sin(2.0 * PI * 880.0 * i / 44100.0) * 12000.0).toInt()
            val off = i * 4
            pcm[off] = (left and 0xFF).toByte()
            pcm[off + 1] = ((left ushr 8) and 0xFF).toByte()
            pcm[off + 2] = (right and 0xFF).toByte()
            pcm[off + 3] = ((right ushr 8) and 0xFF).toByte()
        }

        val encoded = ImaAdpcmCodec.encodeStereoS16LE(pcm)
        assertTrue(encoded.size < pcm.size / 3, "Expected ~4:1 compression, got ${encoded.size} vs ${pcm.size}")

        val decoded = ImaAdpcmCodec.decodeToStereoS16LE(encoded)
        assertEquals(pcm.size, decoded.size)

        var maxErr = 0
        var sumErr = 0L
        for (i in 0 until frames) {
            val off = i * 4
            val origL = (pcm[off + 1].toInt() shl 8) or (pcm[off].toInt() and 0xFF)
            val decL = (decoded[off + 1].toInt() shl 8) or (decoded[off].toInt() and 0xFF)
            val err = abs(origL - decL)
            maxErr = maxOf(maxErr, err)
            sumErr += err
        }
        val meanErr = sumErr.toDouble() / frames
        assertTrue(meanErr < 350.0, "Mean ADPCM error too high: $meanErr")
        assertTrue(maxErr < 4000, "Peak ADPCM error too high: $maxErr")
    }

    @Test
    fun emptyAndTruncatedInputsAreSafe() {
        assertEquals(0, ImaAdpcmCodec.encodeStereoS16LE(ByteArray(0)).size)
        assertEquals(0, ImaAdpcmCodec.decodeToStereoS16LE(ByteArray(0)).size)
        assertEquals(0, ImaAdpcmCodec.decodeToStereoS16LE(ByteArray(5)).size)
    }
}
