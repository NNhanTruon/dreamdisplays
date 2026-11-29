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
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine

/**
 * Client-side receiver for host-decoded video frames and audio chunks.
 *
 * All heavy work runs off the Minecraft client/render thread:
 * - JPEG decoding runs on [decodePool] using an in-memory [MemoryCacheImageInputStream], a reused
 *   [BufferedImage] destination, and a 2-buffer ping-pong direct [ByteBuffer] handoff (zero
 *   steady-state per-frame heap or off-heap allocations).
 * - Audio line opening, IMA-ADPCM decoding, 3D [AudioDspStage] processing, and blocking
 *   [SourceDataLine.write] calls run exclusively on a dedicated background audio thread so the
 *   Minecraft render thread can never stall on audio hardware buffers.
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

    private sealed interface AudioCmd {
        class Open(val sessionId: Long, val rate: Int, val channels: Int) : AudioCmd
        class Chunk(val sessionId: Long, val timestampMs: Long, val adpcm: ByteArray) : AudioCmd
        class Pause(val paused: Boolean) : AudioCmd
        data object CloseLine : AudioCmd
        data object Shutdown : AudioCmd
    }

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
    private val readyFrame = AtomicReference<DecodedRgba?>(null)
    private val spareBuffer = AtomicReference<ByteBuffer?>(null)
    private val lastFrameClockNanos = AtomicLong(0L)
    private val uploader = GpuFrameUploader()

    // Reused per-session JPEG decode state (touched only by drainDecodeQueue under decodeQueued serialization)
    private var jpegReader: ImageReader? = null
    private var reusedImage: BufferedImage? = null
    private var rowRgbaScratch: ByteArray = ByteArray(0)
    private var argbScratch: IntArray = IntArray(0)

    // Bounded non-blocking audio command queue consumed by a dedicated daemon thread
    private val audioQueue = ArrayBlockingQueue<AudioCmd>(AUDIO_QUEUE_CAPACITY)
    private val audioThread = AtomicReference<Thread?>(null)

    fun prepare(audioStage: AudioDspStage?) {
        disposed.set(false)
        dspStage = audioStage
        audioStage?.reset()
        hasFrame = false
        readyFrame.getAndSet(null)?.let { recycleBuffer(it.buffer) }
        pendingJpeg.set(null)
        currentPositionMs = 0L
        audioQueue.clear()
        ensureAudioWorker()
    }

    fun onStreamStart(packet: ServerStreamStart) {
        if (disposed.get()) return
        activeSessionId = packet.sessionId
        streamWidth = packet.width
        streamHeight = packet.height
        durationMs = packet.durationMs
        isLive = packet.isLive
        title = packet.title
        pendingJpeg.set(null)
        readyFrame.getAndSet(null)?.let { recycleBuffer(it.buffer) }
        screen.mediaError = null

        ensureAudioWorker()
        enqueueAudio(AudioCmd.Open(packet.sessionId, packet.sampleRate.coerceIn(8000, 96000), packet.channels.coerceIn(1, 2)))

        if (packet.width > 0 && packet.height > 0) {
            val mc = Minecraft.getInstance()
            if (mc.isSameThread) {
                if (!disposed.get()) screen.allocateExactRgbaTexture(packet.width, packet.height)
            } else {
                mc.execute {
                    if (!disposed.get()) screen.allocateExactRgbaTexture(packet.width, packet.height)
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
        if (currentVolume <= 0.0001) return
        ensureAudioWorker()
        enqueueAudio(AudioCmd.Chunk(packet.sessionId, packet.timestampMs, packet.audioData))
    }

    fun onStreamStop(packet: ServerStreamStop) {
        if (activeSessionId != 0L && packet.sessionId != activeSessionId) return
        if (packet.reason.isNotEmpty()) {
            screen.mediaError = DreamMediaException.Unknown(packet.reason, isFatal = false)
        }
        enqueueAudio(AudioCmd.CloseLine)
    }

    fun setVolume(volume: Float) {
        currentVolume = volume.toDouble().coerceIn(0.0, 2.0)
    }

    fun setPaused(pause: Boolean) {
        paused = pause
        enqueueAudio(AudioCmd.Pause(pause))
    }

    fun isClockRunning(): Boolean = !paused && !disposed.get() &&
        (System.nanoTime() - lastFrameClockNanos.get()) < 3_000_000_000L

    /** Uploads the latest decoded RGBA frame into [tex] on the Minecraft render thread. */
    fun uploadFrame(tex: DisplayTextureResource, onRendered: () -> Unit): Boolean {
        val frame = readyFrame.getAndSet(null) ?: return false
        if (frame.width <= 0 || frame.height <= 0) {
            recycleBuffer(frame.buffer)
            return false
        }

        if (tex.isYuv || tex.width != frame.width || tex.height != frame.height || tex.texture == null) {
            tex.allocateExactRgba(frame.width, frame.height)
        }
        val gpuTex = tex.texture ?: run {
            recycleBuffer(frame.buffer)
            return false
        }
        //? if >=1.21.11 {
        val handle = GpuTextureHandle(gpuTex.getTexture())
        //?} else
        /*val handle = GpuTextureHandle(gpuTex.getId(), frame.width, frame.height)*/
        val ok = uploader.uploadInterleaved(handle, frame.buffer, FramePixelFormat.RGBA32)
        recycleBuffer(frame.buffer)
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
        readyFrame.getAndSet(null)?.let { recycleBuffer(it.buffer) }
        spareBuffer.set(null)
        hasFrame = false
        audioQueue.clear()
        audioQueue.offer(AudioCmd.Shutdown)
        audioThread.getAndSet(null)?.interrupt()
        if (decodeQueued.compareAndSet(false, true)) {
            decodePool.execute(::drainDecodeQueue)
        }
        Minecraft.getInstance().execute { uploader.cleanup() }
    }

    private fun enqueueAudio(cmd: AudioCmd) {
        if (cmd is AudioCmd.Chunk) {
            while (!audioQueue.offer(cmd)) {
                val dropped = audioQueue.poll()
                if (dropped == null) break
                // Preserve control commands if we happened to pop one
                if (dropped !is AudioCmd.Chunk) {
                    audioQueue.offer(dropped)
                    return
                }
            }
            return
        }
        // Control command: make room if full by evicting oldest audio chunk
        while (!audioQueue.offer(cmd)) {
            if (audioQueue.poll() == null) break
        }
    }

    private fun ensureAudioWorker() {
        if (disposed.get() || audioThread.get() != null) return
        val t = Thread(::runAudioLoop, "DD-ServerAudio-${screen.uuid.toString().take(8)}").apply {
            isDaemon = true
        }
        if (audioThread.compareAndSet(null, t)) {
            t.start()
        }
    }

    private fun runAudioLoop() {
        var line: SourceDataLine? = null
        var lineRate = 44100
        var lineChannels = 2

        fun closeLine() {
            line?.let { ln ->
                runCatching { ln.stop() }
                runCatching { ln.flush() }
                runCatching { ln.close() }
            }
            line = null
        }

        try {
            while (!disposed.get()) {
                val cmd = audioQueue.take()
                when (cmd) {
                    is AudioCmd.Shutdown -> break
                    is AudioCmd.CloseLine -> closeLine()
                    is AudioCmd.Pause -> {
                        line?.let { ln ->
                            if (cmd.paused) {
                                runCatching { ln.stop() }
                                runCatching { ln.flush() }
                            } else {
                                runCatching { ln.start() }
                            }
                        }
                    }

                    is AudioCmd.Open -> {
                        closeLine()
                        lineRate = cmd.rate
                        lineChannels = cmd.channels
                        runCatching {
                            val fmt = AudioFormat(lineRate.toFloat(), 16, lineChannels, true, false)
                            val info = DataLine.Info(SourceDataLine::class.java, fmt)
                            if (AudioSystem.isLineSupported(info)) {
                                val opened = AudioSystem.getLine(info) as SourceDataLine
                                val bufBytes = lineRate * lineChannels * 2 / 2 // 500ms buffer
                                opened.open(fmt, bufBytes)
                                if (!paused) opened.start()
                                line = opened
                            }
                        }.onFailure { e ->
                            logger.warn("Failed to open server-stream audio line for {}: {}", screen.uuid, e.message)
                        }
                    }

                    is AudioCmd.Chunk -> {
                        if (paused) continue
                        if (activeSessionId != 0L && cmd.sessionId != activeSessionId) continue
                        val activeLine = line ?: continue
                        if (!activeLine.isOpen) continue

                        val vol = currentVolume
                        if (vol <= 0.0001) continue

                        val pcm = ImaAdpcmCodec.decodeToStereoS16LE(cmd.adpcm)
                        if (pcm.isEmpty()) continue

                        val stage = dspStage
                        if (stage != null) {
                            stage.process(pcm, pcm.size, vol)
                        } else {
                            MediaBufferEffects.applyVolumeS16LE(pcm, pcm.size, vol)
                        }

                        // Drop queued backlog if audio line drifted >350ms behind
                        val queuedBytes = activeLine.bufferSize - activeLine.available()
                        val maxQueue = (lineRate * lineChannels * 2 * 35) / 100
                        if (queuedBytes > maxQueue) {
                            activeLine.flush()
                        }
                        activeLine.write(pcm, 0, pcm.size)
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            closeLine()
            audioThread.set(null)
        }
    }

    private fun drainDecodeQueue() {
        try {
            val reader = jpegReader ?: ImageIO.getImageReadersByFormatName("JPEG").asSequence().firstOrNull()?.also {
                jpegReader = it
            }
            while (!disposed.get()) {
                val job = pendingJpeg.getAndSet(null) ?: break
                if (activeSessionId != 0L && job.sessionId != activeSessionId) continue

                val img = decodeJpeg(reader, job.data) ?: continue
                val w = img.width
                val h = img.height
                if (w <= 0 || h <= 0) continue

                val rgbaBytes = w * h * 4
                val buf = acquireBuffer(rgbaBytes)
                writeRgbaPixels(img, w, h, buf)
                buf.flip()

                val next = DecodedRgba(buf, w, h, job.timestampMs)
                val replaced = readyFrame.getAndSet(next)
                if (replaced != null) {
                    recycleBuffer(replaced.buffer)
                }
            }
        } catch (e: Exception) {
            logger.debug("ServerStreamSession decode error for {}: {}", screen.uuid, e.message)
        } finally {
            if (disposed.get()) {
                runCatching { jpegReader?.dispose() }
                jpegReader = null
                reusedImage = null
            }
            decodeQueued.set(false)
            if (!disposed.get() && pendingJpeg.get() != null && decodeQueued.compareAndSet(false, true)) {
                decodePool.execute(::drainDecodeQueue)
            }
        }
    }

    private fun decodeJpeg(reader: ImageReader?, jpeg: ByteArray): BufferedImage? {
        if (reader == null) {
            return runCatching {
                MemoryCacheImageInputStream(ByteArrayInputStream(jpeg)).use { iis ->
                    ImageIO.read(iis)
                }
            }.getOrNull()
        }
        return runCatching {
            MemoryCacheImageInputStream(ByteArrayInputStream(jpeg)).use { iis ->
                reader.setInput(iis, true, true)
                val w = reader.getWidth(0)
                val h = reader.getHeight(0)
                val param = reader.defaultReadParam
                val dest = reusedImage?.takeIf { it.width == w && it.height == h && it.type == BufferedImage.TYPE_3BYTE_BGR }
                    ?: BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR).also { reusedImage = it }
                param.destination = dest
                reader.read(0, param)
            }
        }.getOrElse {
            // Fallback for grayscale/non-3BYTE_BGR JPEGs
            runCatching {
                MemoryCacheImageInputStream(ByteArrayInputStream(jpeg)).use { iis ->
                    reader.setInput(iis, true, true)
                    reader.read(0)
                }
            }.getOrNull()
        }
    }

    private fun writeRgbaPixels(img: BufferedImage, w: Int, h: Int, dst: ByteBuffer) {
        dst.clear()
        val rawBuf = img.raster.dataBuffer
        if (img.type == BufferedImage.TYPE_3BYTE_BGR && rawBuf is DataBufferByte) {
            val bgr = rawBuf.data
            val rowLen = w * 4
            if (rowRgbaScratch.size < rowLen) rowRgbaScratch = ByteArray(rowLen)
            val row = rowRgbaScratch
            var srcOff = 0
            for (y in 0 until h) {
                var dstOff = 0
                for (x in 0 until w) {
                    val b = bgr[srcOff]
                    val g = bgr[srcOff + 1]
                    val r = bgr[srcOff + 2]
                    srcOff += 3
                    row[dstOff] = r
                    row[dstOff + 1] = g
                    row[dstOff + 2] = b
                    row[dstOff + 3] = 0xFF.toByte()
                    dstOff += 4
                }
                dst.put(row, 0, rowLen)
            }
            return
        }

        // Generic fallback using reusable IntArray
        val totalPx = w * h
        if (argbScratch.size < totalPx) argbScratch = IntArray(totalPx)
        val argb = img.getRGB(0, 0, w, h, argbScratch, 0, w)
        val rowLen = w * 4
        if (rowRgbaScratch.size < rowLen) rowRgbaScratch = ByteArray(rowLen)
        val row = rowRgbaScratch
        var pxIdx = 0
        for (y in 0 until h) {
            var dstOff = 0
            for (x in 0 until w) {
                val px = argb[pxIdx++]
                row[dstOff] = ((px ushr 16) and 0xFF).toByte()
                row[dstOff + 1] = ((px ushr 8) and 0xFF).toByte()
                row[dstOff + 2] = (px and 0xFF).toByte()
                row[dstOff + 3] = ((px ushr 24) and 0xFF).toByte()
                dstOff += 4
            }
            dst.put(row, 0, rowLen)
        }
    }

    private fun acquireBuffer(requiredBytes: Int): ByteBuffer {
        val recycled = spareBuffer.getAndSet(null)
        if (recycled != null && recycled.capacity() >= requiredBytes) {
            recycled.clear()
            return recycled
        }
        return ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
    }

    private fun recycleBuffer(buf: ByteBuffer) {
        buf.clear()
        val prev = spareBuffer.get()
        if (prev == null || buf.capacity() >= prev.capacity()) {
            spareBuffer.set(buf)
        }
    }

    companion object {
        private const val AUDIO_QUEUE_CAPACITY = 24
        private val decodePool = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "DD-ServerFrameDecode").apply { isDaemon = true }
        }
    }
}
