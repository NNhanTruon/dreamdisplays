package com.dreamdisplays.platform.client.displays

import com.dreamdisplays.api.media.audio.AudioDspStage
import com.dreamdisplays.api.media.model.DreamMediaException
import com.dreamdisplays.api.media.model.FramePixelFormat
import com.dreamdisplays.core.protocol.common.packets.ServerAudioChunk
import com.dreamdisplays.core.protocol.common.packets.ServerStreamStart
import com.dreamdisplays.core.protocol.common.packets.ServerStreamStop
import com.dreamdisplays.core.protocol.common.packets.ServerVideoFrame
import com.dreamdisplays.media.player.util.MediaBufferEffects
import com.dreamdisplays.platform.client.render.DisplayTextureResource
import com.dreamdisplays.platform.client.render.GpuFrameUploader
import com.dreamdisplays.platform.client.render.GpuTextureHandle
import com.dreamdisplays.shared.media.ImaAdpcmCodec
import net.minecraft.client.Minecraft
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine

/**
 * Client-side receiver for host-decoded video frames and audio chunks.
 *
 * Receives already-decoded JPEG frames and IMA-ADPCM audio chunks from the Paper server's portable
 * FFmpeg pipeline, uploads frames to [DisplayTextureResource], and feeds 44.1 kHz stereo S16LE PCM
 * through the display's 3D [AudioDspStage] into a local [SourceDataLine].
 */
internal class ServerStreamSession(private val screen: DisplayScreen) {
    private val logger = LoggerFactory.getLogger(javaClass)

    private class DecodedRgba(
        val buffer: ByteBuffer,
        val width: Int,
        val height: Int,
        val timestampMs: Long,
    )

    private class PendingJpeg(
        val sessionId: Long,
        val timestampMs: Long,
        val data: ByteArray,
    )

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    var streamWidth: Int = 0; private set

    @Volatile
    var streamHeight: Int = 0; private set

    @Volatile
    var durationMs: Long = 0L; private set

    @Volatile
    var isLive: Boolean = false; private set

    @Volatile
    var title: String = ""; private set

    @Volatile
    var currentPositionMs: Long = 0L; private set

    @Volatile
    var hasFrame: Boolean = false; private set

    @Volatile
    var paused: Boolean = false; private set

    @Volatile
    private var currentVolume: Double = 1.0

    @Volatile
    private var dspStage: AudioDspStage? = null

    private val disposed = AtomicBoolean(false)
    private val pendingJpeg = AtomicReference<PendingJpeg?>(null)
    private val decodeQueued = AtomicBoolean(false)
    private val decodedFrame = AtomicReference<DecodedRgba?>(null)
    private val lastFrameClockNanos = AtomicLong(0L)
    private val uploader = GpuFrameUploader()

    private val audioLock = Any()
    @Volatile
    private var audioLine: SourceDataLine? = null
    @Volatile
    private var sampleRate: Int = 44100
    @Volatile
    private var channels: Int = 2

    fun prepare(audioStage: AudioDspStage?) {
        disposed.set(false)
        dspStage = audioStage
        audioStage?.reset()
        hasFrame = false
        decodedFrame.set(null)
        pendingJpeg.set(null)
        currentPositionMs = 0L
    }

    fun onStreamStart(packet: ServerStreamStart) {
        if (disposed.get()) return
        activeSessionId = packet.sessionId
        streamWidth = packet.width
        streamHeight = packet.height
        durationMs = packet.durationMs
        isLive = packet.isLive
        title = packet.title
        sampleRate = packet.sampleRate.coerceIn(8000, 96000)
        channels = packet.channels.coerceIn(1, 2)
        pendingJpeg.set(null)
        decodedFrame.set(null)
        screen.mediaError = null
        reopenAudioLine(sampleRate, channels)
        if (packet.width > 0 && packet.height > 0) {
            Minecraft.getInstance().execute {
                if (!disposed.get()) {
                    screen.allocateExactRgbaTexture(packet.width, packet.height)
                }
            }
        }
    }

    fun onVideoFrame(packet: ServerVideoFrame) {
        if (disposed.get()) return
        if (activeSessionId != 0L && packet.sessionId != activeSessionId) return
        if (activeSessionId == 0L) activeSessionId = packet.sessionId
        pendingJpeg.set(PendingJpeg(packet.sessionId, packet.timestampMs, packet.frameData))
        if (decodeQueued.compareAndSet(false, true)) {
            decodePool.execute(::drainDecodeQueue)
        }
    }

    fun onAudioChunk(packet: ServerAudioChunk) {
        if (disposed.get() || paused) return
        if (activeSessionId != 0L && packet.sessionId != activeSessionId) return
        currentPositionMs = packet.timestampMs
        val pcm = ImaAdpcmCodec.decodeToStereoS16LE(packet.audioData)
        if (pcm.isEmpty()) return

        val vol = currentVolume
        if (vol <= 0.0001) return
        val stage = dspStage
        if (stage != null) {
            stage.process(pcm, pcm.size, vol)
        } else {
            MediaBufferEffects.applyVolumeS16LE(pcm, pcm.size, vol)
        }
        synchronized(audioLock) {
            val activeLine = audioLine ?: return
            if (!activeLine.isOpen) return
            // Prevent excessive audio latency buildup on lag spikes (>450ms queued)
            val queuedBytes = activeLine.bufferSize - activeLine.available()
            val maxQueue = (sampleRate * channels * 2 * 45) / 100
            if (queuedBytes > maxQueue) {
                activeLine.flush()
            }
            activeLine.write(pcm, 0, pcm.size)
        }
    }

    fun onStreamStop(packet: ServerStreamStop) {
        if (activeSessionId != 0L && packet.sessionId != activeSessionId) return
        if (packet.reason.isNotEmpty()) {
            screen.mediaError = DreamMediaException.Unknown(packet.reason, isFatal = false)
        }
        closeAudioLine()
    }

    fun setVolume(volume: Float) {
        currentVolume = volume.toDouble().coerceIn(0.0, 2.0)
    }

    fun setPaused(pause: Boolean) {
        paused = pause
        synchronized(audioLock) {
            val ln = audioLine ?: return
            if (pause) {
                runCatching { ln.stop() }
                runCatching { ln.flush() }
            } else {
                runCatching { ln.start() }
            }
        }
    }

    fun isClockRunning(): Boolean = !paused && !disposed.get() &&
        (System.nanoTime() - lastFrameClockNanos.get()) < 3_000_000_000L

    /** Uploads the latest decoded RGBA frame into [tex] on the Minecraft render thread. */
    fun uploadFrame(tex: DisplayTextureResource, onRendered: () -> Unit): Boolean {
        val frame = decodedFrame.getAndSet(null) ?: return false
        if (frame.width <= 0 || frame.height <= 0) return false

        if (tex.isYuv || tex.width != frame.width || tex.height != frame.height || tex.texture == null) {
            tex.allocateExactRgba(frame.width, frame.height)
        }
        val gpuTex = tex.texture ?: return false
        //? if >=1.21.11 {
        val handle = GpuTextureHandle(gpuTex.getTexture())
        //?} else
        /*val handle = GpuTextureHandle(gpuTex.getId(), frame.width, frame.height)*/
        val ok = uploader.uploadInterleaved(handle, frame.buffer, FramePixelFormat.RGBA32)
        if (ok) {
            screen.videoContentAspect = frame.width.toDouble() / frame.height.toDouble()
            currentPositionMs = frame.timestampMs
            lastFrameClockNanos.set(System.nanoTime())
            hasFrame = true
            onRendered()
        }
        return ok
    }

    fun stop() {
        disposed.set(true)
        pendingJpeg.set(null)
        decodedFrame.set(null)
        hasFrame = false
        closeAudioLine()
        Minecraft.getInstance().execute { uploader.cleanup() }
    }

    private fun drainDecodeQueue() {
        try {
            while (!disposed.get()) {
                val job = pendingJpeg.getAndSet(null) ?: break
                if (activeSessionId != 0L && job.sessionId != activeSessionId) continue
                val img = runCatching { ImageIO.read(ByteArrayInputStream(job.data)) }.getOrNull() ?: continue
                val w = img.width
                val h = img.height
                if (w <= 0 || h <= 0) continue

                val argb = img.getRGB(0, 0, w, h, null, 0, w)
                val rgba = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                for (px in argb) {
                    rgba.put(((px ushr 16) and 0xFF).toByte())
                    rgba.put(((px ushr 8) and 0xFF).toByte())
                    rgba.put((px and 0xFF).toByte())
                    rgba.put(((px ushr 24) and 0xFF).toByte())
                }
                rgba.flip()
                decodedFrame.set(DecodedRgba(rgba, w, h, job.timestampMs))
            }
        } catch (e: Exception) {
            logger.debug("ServerStreamSession decode error for {}: {}", screen.uuid, e.message)
        } finally {
            decodeQueued.set(false)
            if (!disposed.get() && pendingJpeg.get() != null && decodeQueued.compareAndSet(false, true)) {
                decodePool.execute(::drainDecodeQueue)
            }
        }
    }

    private fun reopenAudioLine(rate: Int, ch: Int) {
        closeAudioLine()
        synchronized(audioLock) {
            if (disposed.get()) return
            runCatching {
                val fmt = AudioFormat(rate.toFloat(), 16, ch, true, false)
                val info = DataLine.Info(SourceDataLine::class.java, fmt)
                if (!AudioSystem.isLineSupported(info)) return
                val line = AudioSystem.getLine(info) as SourceDataLine
                val bufBytes = rate * ch * 2 / 2 // 500ms line buffer
                line.open(fmt, bufBytes)
                if (!paused) line.start()
                audioLine = line
            }.onFailure { e ->
                logger.warn("Failed to open server-stream audio line for {}: {}", screen.uuid, e.message)
            }
        }
    }

    private fun closeAudioLine() {
        synchronized(audioLock) {
            audioLine?.let { ln ->
                runCatching { ln.stop() }
                runCatching { ln.flush() }
                runCatching { ln.close() }
            }
            audioLine = null
        }
    }

    companion object {
        private val decodePool = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "DD-ServerFrameDecode").apply { isDaemon = true }
        }
    }
}
