package com.dreamdisplays.platform.server.media

import com.dreamdisplays.api.media.model.DreamMediaException
import com.dreamdisplays.core.protocol.common.PacketRegistry
import com.dreamdisplays.core.protocol.common.packets.DreamPacket
import com.dreamdisplays.core.protocol.common.packets.ServerAudioChunk
import com.dreamdisplays.core.protocol.common.packets.ServerStreamStart
import com.dreamdisplays.core.protocol.common.packets.ServerStreamStop
import com.dreamdisplays.core.protocol.common.packets.ServerVideoFrame
import com.dreamdisplays.media.runtime.system.Processes
import com.dreamdisplays.platform.server.MediaSection
import com.dreamdisplays.platform.server.PaperServer
import com.dreamdisplays.platform.server.meta.Scheduler
import com.dreamdisplays.platform.server.meta.ServerCoroutines
import com.dreamdisplays.platform.server.utils.PlatformUtil
import com.dreamdisplays.platform.server.utils.net.V2_CHANNEL
import com.dreamdisplays.shared.media.ImaAdpcmCodec
import com.dreamdisplays.shared.policy.MediaHosts
import io.github.arnodoelinger.platformweaver.PaperOnly
import kotlinx.coroutines.launch
import org.bukkit.entity.Player
import org.jspecify.annotations.NullMarked
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Manages a single display's server-side YouTube resolution + portable FFmpeg video/audio decoding
 * processes, bounded RAM frame/PCM buffers, automatic URL-expiry reconnect, and viewer sync.
 */
@PaperOnly
@NullMarked
class ServerMediaSession(
    val displayId: UUID,
    @Volatile var url: String,
    @Volatile var lang: String,
    private val displayWidthBlocks: Int,
    private val displayHeightBlocks: Int,
    private val qualityCap: Int,
    private val onDurationKnown: (UUID, Long) -> Unit,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    companion object {
        private const val SAMPLE_RATE = 44100
        private const val CHANNELS = 2
        private const val AUDIO_CHUNK_MS = 100L
        private const val AUDIO_CHUNK_BYTES = SAMPLE_RATE * CHANNELS * 2 / 10 // 17,640 bytes = 100ms
        private const val MAX_JPEG_FRAME_BYTES = 512 * 1024
        private const val MAX_RECONNECTS = 3
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }

    private val sessionCounter = AtomicLong(0L)
    private val active = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    var paused: Boolean = false; private set

    @Volatile
    var lastPositionMs: Long = 0L; private set

    @Volatile
    var durationMs: Long = 0L; private set

    @Volatile
    var isLive: Boolean = false; private set

    @Volatile
    var title: String = ""; private set

    @Volatile
    var lastActiveViewerNanos: Long = System.nanoTime()

    private val viewers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    private val videoProcess = AtomicReference<Process?>(null)
    private val audioProcess = AtomicReference<Process?>(null)
    private val runGeneration = AtomicLong(0L)
    private val clockOriginNanos = AtomicLong(0L)
    private val runStartPosMs = AtomicLong(0L)

    @Volatile
    private var resolvedWidth = 640

    @Volatile
    private var resolvedHeight = 360

    @Volatile
    private var activeFps = 15

    @Volatile
    private var latestFrame: ServerVideoFrame? = null

    private val framesEmittedCount = AtomicLong(0L)
    private val audioChunksEmittedCount = AtomicLong(0L)

    @Volatile
    private var cachedStreams: ServerMediaResolver.ResolvedStreams? = null

    fun framesEmitted(): Long = framesEmittedCount.get()
    fun audioChunksEmitted(): Long = audioChunksEmittedCount.get()
    fun latestFrameBytesSize(): Int = latestFrame?.frameData?.size ?: 0

    @Volatile
    private var lastTouchNanos: Long = System.nanoTime()

    fun touchActivity() {
        lastTouchNanos = System.nanoTime()
    }

    fun lastActivityNanos(): Long = lastTouchNanos

    fun viewerCount(): Int = viewers.size

    fun updateViewers(currentViewers: Set<UUID>) {
        val added = currentViewers.filter { it !in viewers }
        viewers.retainAll(currentViewers)
        viewers.addAll(currentViewers)
        if (viewers.isNotEmpty()) {
            lastActiveViewerNanos = System.nanoTime()
        }
        if (added.isNotEmpty() && active.get() && !closed.get()) {
            val sid = sessionCounter.get()
            if (sid > 0L) {
                val startPacket = ServerStreamStart(
                    id = displayId,
                    sessionId = sid,
                    width = resolvedWidth,
                    height = resolvedHeight,
                    fps = activeFps,
                    sampleRate = SAMPLE_RATE,
                    channels = CHANNELS,
                    durationMs = durationMs,
                    isLive = isLive,
                    title = title,
                )
                sendPacketTo(added, startPacket)
                latestFrame?.let { frame -> sendPacketTo(added, frame) }
            }
        }
    }

    /** Starts or restarts FFmpeg decoding at [positionMs] unless [paused] is true. */
    fun startOrSeek(positionMs: Long, startPaused: Boolean, forceReResolve: Boolean = false) {
        if (closed.get()) return
        touchActivity()
        paused = startPaused
        val clampedPos = positionMs.coerceAtLeast(0L)
        lastPositionMs = clampedPos

        stopProcessesOnly()
        val gen = runGeneration.incrementAndGet()

        if (startPaused) {
            active.set(false)
            return
        }

        if (!ServerFFmpegManager.isReady) {
            broadcastStop("Server FFmpeg is not available.")
            return
        }

        active.set(true)
        ServerCoroutines.io.launch {
            runSessionLoop(gen, clampedPos, forceReResolve, reconnectAttempt = 0)
        }
    }

    fun setPaused(pause: Boolean, positionMs: Long? = null) {
        if (closed.get()) return
        touchActivity()
        val pos = positionMs ?: estimatedPositionMs()
        if (pause) {
            if (paused) return
            paused = true
            lastPositionMs = pos
            runGeneration.incrementAndGet()
            active.set(false)
            stopProcessesOnly()
        } else {
            if (!paused && active.get() && videoProcess.get() != null) return
            startOrSeek(pos, startPaused = false, forceReResolve = false)
        }
    }

    fun estimatedPositionMs(): Long {
        val origin = clockOriginNanos.get()
        if (!active.get() || paused || origin <= 0L) return lastPositionMs
        val elapsedMs = ((System.nanoTime() - origin) / 1_000_000L).coerceAtLeast(0L)
        val raw = runStartPosMs.get() + elapsedMs
        val dur = durationMs
        return if (dur > 0L && !isLive) raw.coerceAtMost(dur) else raw
    }

    fun stop(reason: String = "") {
        closed.set(true)
        active.set(false)
        runGeneration.incrementAndGet()
        stopProcessesOnly()
        latestFrame = null
        cachedStreams = null
        if (viewers.isNotEmpty()) {
            broadcastStop(reason)
        }
        viewers.clear()
    }

    /** Stops FFmpeg processes while keeping session metadata so playback resumes cleanly when viewers return. */
    fun suspendForIdle() {
        if (!active.get() || paused) return
        lastPositionMs = estimatedPositionMs()
        active.set(false)
        runGeneration.incrementAndGet()
        stopProcessesOnly()
    }

    fun isSuspendedIdle(): Boolean = !closed.get() && !paused && !active.get() && viewers.isEmpty()

    fun isActivelyDecoding(): Boolean = !closed.get() && active.get() && !paused

    private fun stopProcessesOnly() {
        videoProcess.getAndSet(null)?.let { runCatching { Processes.destroyTree(it) } }
        audioProcess.getAndSet(null)?.let { runCatching { Processes.destroyTree(it) } }
    }

    private fun runSessionLoop(
        gen: Long,
        startPosMs: Long,
        forceReResolve: Boolean,
        reconnectAttempt: Int,
    ) {
        if (closed.get() || runGeneration.get() != gen || paused) return

        val mediaCfg = PaperServer.config.media
        val ffmpeg = ServerFFmpegManager.ffmpegPath ?: return

        val streams = runCatching {
            if (forceReResolve) ServerMediaResolver.invalidate(url)
            val existing = if (!forceReResolve) cachedStreams else null
            existing ?: ServerMediaResolver.resolve(url, lang, effectiveMaxHeight(mediaCfg)).also {
                cachedStreams = it
            }
        }.getOrElse { e ->
            val cleanErr = sanitizeLogError(e.message)
            logger.warn("[DreamDisplays] Media resolution failed for {}: {}", displayId, cleanErr)
            if (runGeneration.get() == gen && !closed.get()) {
                if (e is DreamMediaException && !e.isFatal && reconnectAttempt < MAX_RECONNECTS) {
                    Thread.sleep(750L * (reconnectAttempt + 1))
                    if (runGeneration.get() == gen && !closed.get() && !paused) {
                        cachedStreams = null
                        runSessionLoop(gen, startPosMs, forceReResolve = true, reconnectAttempt = reconnectAttempt + 1)
                        return
                    }
                }
                active.set(false)
                broadcastStop(cleanErr)
            }
            return
        }

        if (closed.get() || runGeneration.get() != gen || paused) return

        durationMs = streams.durationMs
        isLive = streams.isLive
        title = streams.title
        if (durationMs > 0L) {
            onDurationKnown(displayId, durationMs)
        }

        val (targetW, targetH) = computeTargetBounds(mediaCfg)
        val fps = mediaCfg.max_fps.coerceIn(5, 30)
        activeFps = fps
        resolvedWidth = targetW
        resolvedHeight = targetH

        val seekMs = if (streams.isLive || !streams.isSeekable) 0L else startPosMs.coerceAtLeast(0L)
        runStartPosMs.set(seekMs)
        lastPositionMs = seekMs
        clockOriginNanos.set(0L)

        val sid = sessionCounter.incrementAndGet()
        broadcastToViewers(
            ServerStreamStart(
                id = displayId,
                sessionId = sid,
                width = targetW,
                height = targetH,
                fps = fps,
                sampleRate = SAMPLE_RATE,
                channels = CHANNELS,
                durationMs = durationMs,
                isLive = isLive,
                title = title,
            )
        )

        logger.info("[DreamDisplays] Starting server-side FFmpeg.")
        val videoCmd = buildVideoCommand(ffmpeg, streams.videoUrl, targetW, targetH, fps, seekMs, mediaCfg)
        val vProc = runCatching { ProcessBuilder(videoCmd).start() }.getOrElse { e ->
            logger.warn("Failed to start FFmpeg video for {}: {}", displayId, e.message)
            if (runGeneration.get() == gen && !closed.get()) {
                active.set(false)
                broadcastStop("FFmpeg failed to start: ${e.message}")
            }
            return
        }
        if (!videoProcess.compareAndSet(null, vProc)) {
            Processes.destroyTree(vProc)
            return
        }
        runCatching { vProc.outputStream.close() }
        val vStderr = StringBuilder()
        val vStderrThread = Processes.collector(vProc.errorStream, vStderr, "DD-FFmpeg-v-err-$displayId").also { it.start() }

        val aProc = streams.audioUrl?.let { aUrl ->
            val audioCmd = buildAudioCommand(ffmpeg, aUrl, seekMs)
            runCatching { ProcessBuilder(audioCmd).start() }.getOrNull()?.also { proc ->
                if (!audioProcess.compareAndSet(null, proc)) {
                    Processes.destroyTree(proc)
                } else {
                    runCatching { proc.outputStream.close() }
                    Processes.drainAsync(proc.errorStream)
                }
            }
        }

        val audioThread = aProc?.let { proc ->
            Thread({ streamAudioLoop(gen, sid, seekMs, proc.inputStream) }, "DD-FFmpeg-audio-$displayId")
                .apply { isDaemon = true; start() }
        }

        val exitClean = streamVideoLoop(gen, sid, seekMs, fps, vProc.inputStream)

        runCatching { vProc.waitFor() }
        vStderrThread.join(1_000)
        videoProcess.compareAndSet(vProc, null)
        aProc?.let {
            audioProcess.compareAndSet(it, null)
            Processes.destroyTree(it)
        }
        audioThread?.join(1_000)

        if (closed.get() || runGeneration.get() != gen || paused) return

        val posNow = estimatedPositionMs()
        val nearEnd = !isLive && durationMs > 0L && posNow >= durationMs - 2_500L

        if (!exitClean && !nearEnd && reconnectAttempt < MAX_RECONNECTS) {
            logger.info(
                "[DreamDisplays] Stream {} dropped at {} ms ({}); refreshing URL & reconnecting ({}/{})",
                displayId, posNow, sanitizeLogError(vStderr.toString().trim()).take(140), reconnectAttempt + 1, MAX_RECONNECTS,
            )
            Thread.sleep(500L * (reconnectAttempt + 1))
            if (closed.get() || runGeneration.get() != gen || paused) return
            cachedStreams = null
            runSessionLoop(gen, posNow, forceReResolve = true, reconnectAttempt = reconnectAttempt + 1)
            return
        }

        if (nearEnd && !isLive) {
            // VOD finished naturally: loop or mark paused at 0 depending on mode handled by caller/timeline
            lastPositionMs = 0L
            cachedStreams = null
            runSessionLoop(gen, 0L, forceReResolve = false, reconnectAttempt = 0)
            return
        }

        active.set(false)
        val errMsg = vStderr.toString().trim().take(180)
        if (errMsg.isNotEmpty()) broadcastStop(errMsg) else broadcastStop("")
    }

    private fun streamVideoLoop(
        gen: Long,
        sid: Long,
        seekMs: Long,
        fps: Int,
        input: InputStream,
    ): Boolean {
        val frameIntervalNs = 1_000_000_000L / fps.coerceAtLeast(1)
        val frameBuf = ByteArrayOutputStream(32 * 1024)
        var frameIndex = 0L
        var anyFrame = false

        var prevByte = -1
        var insideFrame = false

        val readBuf = ByteArray(16 * 1024)
        while (!closed.get() && runGeneration.get() == gen && !paused) {
            val n = runCatching { input.read(readBuf) }.getOrDefault(-1)
            if (n <= 0) break

            for (i in 0 until n) {
                val b = readBuf[i].toInt() and 0xFF
                if (!insideFrame) {
                    if (prevByte == 0xFF && b == 0xD8) {
                        insideFrame = true
                        frameBuf.reset()
                        frameBuf.write(0xFF)
                        frameBuf.write(0xD8)
                    }
                    prevByte = b
                    continue
                }

                if (frameBuf.size() < MAX_JPEG_FRAME_BYTES) {
                    frameBuf.write(b)
                } else {
                    // Safety valve: drop oversized corrupt frame
                    insideFrame = false
                    frameBuf.reset()
                    prevByte = b
                    continue
                }

                if (prevByte == 0xFF && b == 0xD9) {
                    val jpeg = frameBuf.toByteArray()
                    insideFrame = false
                    frameBuf.reset()
                    prevByte = -1

                    val dims = parseJpegDimensions(jpeg)
                    val w = dims?.first ?: resolvedWidth
                    val h = dims?.second ?: resolvedHeight
                    resolvedWidth = w
                    resolvedHeight = h

                    val now = System.nanoTime()
                    clockOriginNanos.compareAndSet(0L, now)
                    val origin = clockOriginNanos.get()
                    val targetNs = origin + frameIndex * frameIntervalNs
                    val waitNs = targetNs - now
                    if (waitNs > 2_000_000L) {
                        val ms = (waitNs / 1_000_000L).coerceAtMost(250L)
                        runCatching { Thread.sleep(ms) }
                    }
                    if (closed.get() || runGeneration.get() != gen || paused) break

                    val tsMs = seekMs + (frameIndex * 1000L) / fps
                    lastPositionMs = tsMs
                    val packet = ServerVideoFrame(
                        id = displayId,
                        sessionId = sid,
                        timestampMs = tsMs,
                        width = w,
                        height = h,
                        frameData = jpeg,
                    )
                    latestFrame = packet
                    if (frameIndex == 0L) {
                        logger.info("[DreamDisplays] Video decoding initialized.")
                    }
                    framesEmittedCount.incrementAndGet()
                    broadcastToViewers(packet)
                    frameIndex++
                    anyFrame = true
                    continue
                }
                prevByte = b
            }
        }
        return anyFrame
    }

    private fun streamAudioLoop(
        gen: Long,
        sid: Long,
        seekMs: Long,
        input: InputStream,
    ) {
        val pcmBuf = ByteArray(AUDIO_CHUNK_BYTES)
        var chunkIndex = 0L

        while (!closed.get() && runGeneration.get() == gen && !paused) {
            var filled = 0
            while (filled < AUDIO_CHUNK_BYTES) {
                val n = runCatching { input.read(pcmBuf, filled, AUDIO_CHUNK_BYTES - filled) }.getOrDefault(-1)
                if (n <= 0) break
                filled += n
            }
            if (filled <= 0) break

            val now = System.nanoTime()
            clockOriginNanos.compareAndSet(0L, now)
            val origin = clockOriginNanos.get()
            // Pace slightly ahead (25ms lead) so client SourceDataLine never underruns
            val targetNs = origin + chunkIndex * AUDIO_CHUNK_MS * 1_000_000L - 25_000_000L
            val waitNs = targetNs - now
            if (waitNs > 3_000_000L) {
                runCatching { Thread.sleep((waitNs / 1_000_000L).coerceAtMost(200L)) }
            }
            if (closed.get() || runGeneration.get() != gen || paused) break

            val adpcm = ImaAdpcmCodec.encodeStereoS16LE(pcmBuf, filled)
            if (adpcm.isNotEmpty()) {
                val tsMs = seekMs + chunkIndex * AUDIO_CHUNK_MS
                audioChunksEmittedCount.incrementAndGet()
                broadcastToViewers(
                    ServerAudioChunk(
                        id = displayId,
                        sessionId = sid,
                        timestampMs = tsMs,
                        audioData = adpcm,
                    )
                )
            }
            chunkIndex++
            if (filled < AUDIO_CHUNK_BYTES) break
        }
    }

    private fun effectiveMaxHeight(mediaCfg: MediaSection): Int {
        val cap = qualityCap.takeIf { it > 0 } ?: mediaCfg.max_height
        return minOf(mediaCfg.max_height, cap).coerceIn(144, 1080)
    }

    private fun computeTargetBounds(mediaCfg: MediaSection): Pair<Int, Int> {
        val maxH = effectiveMaxHeight(mediaCfg)
        val ratio = displayWidthBlocks.toDouble() / displayHeightBlocks.coerceAtLeast(1).toDouble()
        val w = (maxH * ratio).roundToInt().let { (it and 1.inv()).coerceIn(160, 1280) }
        val h = (maxH and 1.inv()).coerceIn(144, 1080)
        return w to h
    }

    private fun buildVideoCommand(
        ffmpeg: String,
        streamUrl: String,
        maxW: Int,
        maxH: Int,
        fps: Int,
        seekMs: Long,
        mediaCfg: MediaSection,
    ): List<String> = buildList {
        add(ffmpeg)
        addAll(listOf("-hide_banner", "-loglevel", "error", "-nostdin"))
        addAll(listOf("-threads", mediaCfg.ffmpeg_threads.toString()))
        if (streamUrl.startsWith("http://") || streamUrl.startsWith("https://")) {
            addAll(httpHeaderArgs(streamUrl))
            addAll(listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5", "-rw_timeout", "15000000"))
        }
        if (seekMs > 0L) {
            addAll(listOf("-ss", "%.3f".format(Locale.ROOT, seekMs / 1000.0)))
        }
        addAll(listOf("-i", streamUrl))
        add("-an")
        addAll(
            listOf(
                "-vf",
                "scale='min(iw,$maxW)':'min(ih,$maxH)':force_original_aspect_ratio=decrease:force_divisible_by=2,fps=$fps",
            )
        )
        addAll(listOf("-map_metadata", "-1", "-c:v", "mjpeg", "-q:v", mediaCfg.mjpeg_quality.toString(), "-f", "image2pipe", "-"))
    }

    private fun buildAudioCommand(ffmpeg: String, streamUrl: String, seekMs: Long): List<String> = buildList {
        add(ffmpeg)
        addAll(listOf("-hide_banner", "-loglevel", "error", "-nostdin"))
        addAll(listOf("-threads", "1"))
        if (streamUrl.startsWith("http://") || streamUrl.startsWith("https://")) {
            addAll(httpHeaderArgs(streamUrl))
            addAll(listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5", "-rw_timeout", "15000000"))
        }
        if (seekMs > 0L) {
            addAll(listOf("-ss", "%.3f".format(Locale.ROOT, seekMs / 1000.0)))
        }
        addAll(listOf("-i", streamUrl))
        addAll(listOf("-vn", "-ac", CHANNELS.toString(), "-ar", SAMPLE_RATE.toString(), "-f", "s16le", "-"))
    }

    private fun httpHeaderArgs(streamUrl: String): List<String> {
        val referer = MediaHosts.refererFor(streamUrl)?.let { "Referer: $it\r\n" }.orEmpty()
        return listOf("-headers", "User-Agent: $USER_AGENT\r\n$referer")
    }

    private fun broadcastStop(reason: String) {
        broadcastToViewers(ServerStreamStop(id = displayId, sessionId = sessionCounter.get(), reason = reason))
    }

    private fun broadcastToViewers(packet: DreamPacket) {
        val targetIds = viewers.toList()
        if (targetIds.isEmpty()) return
        sendPacketTo(targetIds, packet)
    }

    private fun sendPacketTo(targetIds: Collection<UUID>, packet: DreamPacket) {
        val bytes = runCatching { PacketRegistry.encode(packet) }.getOrNull() ?: return
        val plugin = PaperServer.getInstance()
        if (PlatformUtil.isFolia) {
            for (uid in targetIds) {
                Scheduler.runTrackedPlayer(uid) { player ->
                    sendBytes(plugin, player, bytes)
                }
            }
            return
        }
        val srv = plugin.server
        for (uid in targetIds) {
            val player = srv.getPlayer(uid) ?: continue
            sendBytes(plugin, player, bytes)
        }
    }

    private fun sendBytes(plugin: PaperServer, player: Player, bytes: ByteArray) {
        if (!player.isOnline) return
        runCatching { player.sendPluginMessage(plugin, V2_CHANNEL, bytes) }
    }

    private fun sanitizeLogError(msg: String?): String {
        if (msg.isNullOrBlank()) return "unknown error"
        return msg
            .replace(Regex("https?://[^\\s\"']*googlevideo\\.com[^\\s\"']*"), "[redacted-stream-url]")
            .replace(Regex("(Authorization|Cookie):\\s*[^\\r\\n]+", RegexOption.IGNORE_CASE), "$1: [redacted]")
            .take(240)
    }

    private fun parseJpegDimensions(jpeg: ByteArray): Pair<Int, Int>? {
        var i = 2
        while (i + 8 < jpeg.size) {
            if ((jpeg[i].toInt() and 0xFF) != 0xFF) {
                i++
                continue
            }
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) break
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD7) {
                i += 2
                continue
            }
            val segLen = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            if (segLen < 2 || i + 2 + segLen > jpeg.size) break
            if (marker == 0xC0 || marker == 0xC1 || marker == 0xC2) {
                if (i + 9 < jpeg.size) {
                    val h = ((jpeg[i + 5].toInt() and 0xFF) shl 8) or (jpeg[i + 6].toInt() and 0xFF)
                    val w = ((jpeg[i + 7].toInt() and 0xFF) shl 8) or (jpeg[i + 8].toInt() and 0xFF)
                    if (w > 0 && h > 0) return w to h
                }
                break
            }
            i += 2 + segLen
        }
        return null
    }
}
