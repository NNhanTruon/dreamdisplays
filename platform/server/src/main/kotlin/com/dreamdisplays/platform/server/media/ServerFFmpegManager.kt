package com.dreamdisplays.platform.server.media

import com.dreamdisplays.media.runtime.system.Processes
import com.dreamdisplays.platform.server.MediaSection
import io.github.arnodoelinger.platformweaver.PaperOnly
import org.jspecify.annotations.NullMarked
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Discovers, validates, and manages the portable `ffmpeg` and `ffprobe` executables inside the
 * server working directory (no root or system install required).
 */
@PaperOnly
@NullMarked
object ServerFFmpegManager {
    private val logger = LoggerFactory.getLogger(javaClass)

    data class Status(
        val ready: Boolean = false,
        val ffmpegPath: String? = null,
        val ffprobePath: String? = null,
        val ffmpegVersion: String = "",
        val ffprobeVersion: String = "",
        val hasH264: Boolean = false,
        val hasHevc: Boolean = false,
        val hasVp9: Boolean = false,
        val hasAv1: Boolean = false,
        val hasAac: Boolean = false,
        val hasOpus: Boolean = false,
        val hasMjpeg: Boolean = false,
        val error: String? = null,
    )

    @Volatile
    var status: Status = Status(); private set

    val isReady: Boolean get() = status.ready
    val ffmpegPath: String? get() = status.ffmpegPath
    val ffprobePath: String? get() = status.ffprobePath

    /** Probes configured and fallback binary paths, checks executable permissions, version, and codecs. */
    @Synchronized
    fun init(media: MediaSection): Status {
        val ffmpegCandidates = buildList {
            if (media.ffmpeg_executable.isNotBlank()) add(media.ffmpeg_executable.trim())
            add("./tools/ffmpeg/bin/ffmpeg")
            add("./ffmpeg/bin/ffmpeg")
            add("./ffmpeg/ffmpeg")
            add("ffmpeg")
        }.distinct()

        val ffprobeCandidates = buildList {
            if (media.ffprobe_executable.isNotBlank()) add(media.ffprobe_executable.trim())
            add("./tools/ffmpeg/bin/ffprobe")
            add("./ffmpeg/bin/ffprobe")
            add("./ffmpeg/ffprobe")
            add("ffprobe")
        }.distinct()

        val resolvedFfmpeg = resolveExecutable(ffmpegCandidates, "-version")
        val resolvedFfprobe = resolveExecutable(ffprobeCandidates, "-version")

        if (resolvedFfmpeg == null) {
            val s = Status(
                ready = false,
                ffprobePath = resolvedFfprobe?.first,
                ffprobeVersion = resolvedFfprobe?.second.orEmpty(),
                error = "No usable executable FFmpeg binary found (checked: ${ffmpegCandidates.joinToString()}).",
            )
            status = s
            logger.warn("ServerFFmpegManager: {}", s.error)
            return s
        }

        val (ffBin, ffVer) = resolvedFfmpeg
        val codecsOut = runCommand(listOf(ffBin, "-hide_banner", "-codecs"), timeoutSec = 5)
        val hasH264 = codecsOut.contains(" h264 ")
        val hasHevc = codecsOut.contains(" hevc ")
        val hasVp9 = codecsOut.contains(" vp9 ")
        val hasAv1 = codecsOut.contains(" av1 ")
        val hasAac = codecsOut.contains(" aac ")
        val hasOpus = codecsOut.contains(" opus ")
        val hasMjpeg = codecsOut.contains(" mjpeg ")

        val s = Status(
            ready = hasMjpeg,
            ffmpegPath = ffBin,
            ffprobePath = resolvedFfprobe?.first,
            ffmpegVersion = ffVer,
            ffprobeVersion = resolvedFfprobe?.second.orEmpty(),
            hasH264 = hasH264,
            hasHevc = hasHevc,
            hasVp9 = hasVp9,
            hasAv1 = hasAv1,
            hasAac = hasAac,
            hasOpus = hasOpus,
            hasMjpeg = hasMjpeg,
            error = if (hasMjpeg) null else "FFmpeg binary lacks mjpeg encoder required for frame streaming.",
        )
        status = s

        if (s.ready) {
            logger.info(
                "Portable FFmpeg ready: {} ({}) | ffprobe={} | codecs[h264={}, hevc={}, vp9={}, av1={}, aac={}, opus={}, mjpeg={}]",
                ffBin,
                ffVer.ifBlank { "unknown" },
                resolvedFfprobe?.first ?: "missing",
                hasH264, hasHevc, hasVp9, hasAv1, hasAac, hasOpus, hasMjpeg,
            )
        } else {
            logger.warn("ServerFFmpegManager disabled: {}", s.error)
        }
        return s
    }

    private fun resolveExecutable(candidates: List<String>, versionFlag: String): Pair<String, String>? {
        for (raw in candidates) {
            val file = File(raw)
            val cmdPath = if (raw.contains('/') || raw.contains('\\')) {
                if (!file.isFile) continue
                if (!file.canExecute()) Processes.markExecutable(file.toPath())
                if (!file.canExecute()) {
                    logger.warn("Binary {} exists but is not executable.", file.absolutePath)
                    continue
                }
                file.absolutePath
            } else {
                raw
            }

            val out = runCommand(listOf(cmdPath, versionFlag), timeoutSec = 4)
            if (out.isNotBlank() && (out.contains("ffmpeg version", ignoreCase = true) || out.contains("ffprobe version", ignoreCase = true))) {
                val firstLine = out.lineSequence().firstOrNull()?.trim().orEmpty()
                return cmdPath to firstLine
            }
        }
        return null
    }

    private fun runCommand(cmd: List<String>, timeoutSec: Long): String = runCatching {
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        val p = pb.start()
        runCatching { p.outputStream.close() }
        val sink = StringBuilder()
        val reader = Processes.collector(p.inputStream, sink, "FFmpeg-probe").also { it.start() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            Processes.destroyTree(p)
            return ""
        }
        reader.join(1_500)
        if (p.exitValue() != 0) "" else sink.toString()
    }.getOrDefault("")
}
