package com.dreamdisplays.platform.server.media

import com.dreamdisplays.api.media.model.DreamMediaException
import com.dreamdisplays.api.media.source.MediaMetadata
import com.dreamdisplays.api.media.source.MediaSource
import com.dreamdisplays.api.media.source.ResolvedMedia
import com.dreamdisplays.api.media.stream.MediaStream
import com.dreamdisplays.api.media.stream.StreamPreferences
import com.dreamdisplays.media.source.DefaultMediaResolverProvider
import com.dreamdisplays.media.source.DefaultMediaResolverRegistry
import com.dreamdisplays.media.source.DefaultStreamSelector
import com.dreamdisplays.media.source.youtube.NewPipeResolver
import com.dreamdisplays.media.source.youtube.ResolverConfig
import com.dreamdisplays.media.source.youtube.YtDlp
import com.dreamdisplays.media.source.youtube.YtDlpResolver
import com.dreamdisplays.media.source.youtube.binary.YtDlpBinary
import com.dreamdisplays.media.source.youtube.binary.YtDlpJsRuntime
import com.dreamdisplays.media.source.youtube.cookie.CookieSource
import com.dreamdisplays.media.source.youtube.newpipe.NewPipeStreamExtraction
import com.dreamdisplays.platform.server.PaperServer
import io.github.arnodoelinger.platformweaver.PaperOnly
import org.jspecify.annotations.NullMarked
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Reuses Dream Displays' `:media:source` resolver chain (`NewPipeResolver` -> `YtDlpResolver`, plus
 * `DirectStreamResolver` and platform extractors) on the Paper hosting server to obtain direct
 * playable media stream URLs without downloading complete files.
 */
@PaperOnly
@NullMarked
object ServerMediaResolver {
    private val logger = LoggerFactory.getLogger("DreamDisplays")
    private val registry = DefaultMediaResolverRegistry().apply {
        DefaultMediaResolverProvider.resolvers().forEach(::register)
    }
    private val selector = DefaultStreamSelector()

    data class ResolvedStreams(
        val videoUrl: String,
        val audioUrl: String?,
        val durationMs: Long,
        val isLive: Boolean,
        val isSeekable: Boolean,
        val title: String,
        val sourceFps: Double?,
    )

    fun warmUp() {
        syncConfig()
        runCatching { NewPipeResolver.ensureInitialized() }
            .onFailure { logger.debug("NewPipe server warmup failed: {}", it.message) }
    }

    /** Syncs server `[media]` proxy and `cookies.txt` settings into `:media:source`. */
    fun syncConfig() {
        val mediaCfg = PaperServer.config.media
        ResolverConfig.provider = object : ResolverConfig.Provider {
            override val ytdlpProxy: String get() = mediaCfg.youtube_proxy
            override val ytdlpCookieSource: CookieSource get() = CookieSource.NONE
        }
        val configuredCookies = mediaCfg.youtube_cookies_file.trim()
        if (configuredCookies.isNotEmpty()) {
            val src = Path.of(configuredCookies)
            val dst = YtDlpBinary.bundledDir.resolve("cookies.txt")
            if (Files.isRegularFile(src) && src.toAbsolutePath().normalize() != dst.toAbsolutePath().normalize()) {
                runCatching {
                    Files.createDirectories(dst.parent)
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING)
                }.onFailure { e ->
                    logger.warn("[DreamDisplays] Failed to sync YouTube cookies file {}: {}", src, e.message)
                }
            }
        }
    }

    /** Drops cached resolutions for [rawUrl] so the next resolve fetches fresh YouTube direct URLs. */
    fun invalidate(rawUrl: String) {
        runCatching { NewPipeResolver.invalidate(rawUrl) }
        runCatching { YtDlp.invalidateCache(rawUrl) }
    }

    /** Resolves [rawUrl] and selects video <= [maxHeight] + preferred audio language [lang]. */
    fun resolve(rawUrl: String, lang: String, maxHeight: Int): ResolvedStreams {
        syncConfig()
        val source = MediaSource.from(rawUrl)
        val resolved: ResolvedMedia = if (source is MediaSource.YouTube) {
            resolveYouTubeSequentially(source, rawUrl)
        } else {
            registry.resolve(source).also {
                logger.info("[DreamDisplays] Direct stream URL resolved.")
            }
        }

        val prefs = StreamPreferences(
            maxHeight = maxHeight,
            preferFps60 = false,
            preferredAudioTrack = null,
            preferredAudioLanguage = lang.ifBlank { null },
            allowHdr = false,
        )
        val selected = selector.select(resolved.streams, prefs)
        val video: MediaStream = selected.videoStream
            ?: resolved.streams.firstOrNull { it.type.hasVideo }
            ?: resolved.streams.firstOrNull()
            ?: error("No playable stream returned")

        val audioUrl = selected.audioStream?.url?.takeIf { it.isNotBlank() && it != video.url }
            ?: if (video.type.hasAudio) video.url else null

        return ResolvedStreams(
            videoUrl = video.url,
            audioUrl = audioUrl,
            durationMs = resolved.metadata.durationMs ?: 0L,
            isLive = resolved.isLive,
            isSeekable = resolved.isSeekable,
            title = resolved.metadata.title.orEmpty(),
            sourceFps = video.fps,
        )
    }

    private fun resolveYouTubeSequentially(source: MediaSource.YouTube, rawUrl: String): ResolvedMedia {
        // Step 1: NewPipe fast path (with single-resolution fallback before invoking yt-dlp)
        val viaNewPipe = runCatching { NewPipeResolver.resolve(source) }.getOrNull()
            ?: resolveNewPipeUsable(rawUrl)
        if (viaNewPipe != null) {
            logger.info("[DreamDisplays] Direct stream URL resolved.")
            return viaNewPipe
        }

        // Step 2: Explicit yt-dlp fallback
        logger.info("[DreamDisplays] NewPipe resolution failed.")
        logger.info("[DreamDisplays] Starting yt-dlp fallback.")

        val cmd = runCatching { YtDlpBinary.resolveCommand() }.getOrElse { e ->
            throw DreamMediaException.Unknown(
                "yt-dlp executable unavailable: ${sanitizeError(e.message)}",
                isFatal = true,
            )
        }
        if (cmd.isEmpty()) {
            throw DreamMediaException.Unknown("yt-dlp executable could not be detected.", isFatal = true)
        }
        logger.info("[DreamDisplays] yt-dlp executable detected.")

        val ytVersion = YtDlpBinary.detectVersion() ?: "unknown"
        logger.info("[DreamDisplays] yt-dlp version: {}", ytVersion)

        val jsRuntime = YtDlpJsRuntime.describeActive()
        logger.info("[DreamDisplays] JavaScript runtime: {}", jsRuntime)
        if (jsRuntime == "unavailable") {
            logger.warn("[DreamDisplays] JavaScript runtime (Deno) is unavailable; yt-dlp extraction may fail on YouTube.")
        }

        logger.info("[DreamDisplays] Extracting YouTube stream information.")
        val viaYtDlp = runCatching { YtDlpResolver.resolve(source) }.getOrElse { e ->
            throw classifyYtDlpFailure(e)
        }
        logger.info("[DreamDisplays] Direct stream URL resolved.")
        return viaYtDlp
    }

    private fun resolveNewPipeUsable(rawUrl: String): ResolvedMedia? {
        NewPipeResolver.ensureInitialized()
        val np = NewPipeStreamExtraction.extract(rawUrl) ?: return null
        val all = np.streams
        if (all.none { it.hasVideo() } || all.none { it.hasAudio() }) return null
        val direct = all.filterNot { it.protocol?.contains("m3u8") == true }
        val chosen = if (!np.isLive && direct.any { it.hasVideo() } && direct.any { it.hasAudio() }) direct else all
        return ResolvedMedia(
            streams = chosen.map { it.toMediaStream() },
            metadata = MediaMetadata(
                title = np.title,
                uploader = np.uploader,
                durationMs = np.durationNanos.takeIf { it > 0L }?.div(1_000_000L),
                thumbnailUrl = np.thumbnailUrl,
                viewCount = np.viewCount,
                likeCount = np.likeCount,
                uploadDate = null,
            ),
            isLive = np.isLive,
            isSeekable = np.isSeekable,
            subtitles = np.subtitles,
        )
    }

    private fun classifyYtDlpFailure(e: Throwable): DreamMediaException {
        val raw = sanitizeError(e.message)
        val lower = raw.lowercase()
        return when {
            lower.contains("not a bot") || lower.contains("sign in to confirm") ||
                lower.contains("login_required") || lower.contains("--cookies") ->
                DreamMediaException.Unknown(
                    "YouTube authentication required (bot check on hosting IP). Upload Netscape cookies to plugins/DreamDisplays/cookies.txt or set media.youtube_proxy in config.toml.",
                    isFatal = true,
                )

            lower.contains("video unavailable") || lower.contains("private video") ||
                lower.contains("members-only") || lower.contains("unsupported url") ||
                lower.contains("no playable streams") || lower.contains("requested format is not available") ->
                DreamMediaException.Unknown(
                    "Unsupported format or unavailable YouTube video: $raw",
                    isFatal = true,
                )

            lower.contains("timed out") || lower.contains("connection") ||
                lower.contains("unknownhost") || lower.contains("http error 429") ||
                lower.contains("http error 5") || lower.contains("network") ->
                DreamMediaException.Unknown(
                    "Network error while extracting YouTube stream via yt-dlp: $raw",
                    isFatal = false,
                )

            else ->
                DreamMediaException.Unknown(
                    "YouTube metadata/stream extraction failed in yt-dlp: $raw",
                    isFatal = false,
                )
        }
    }

    private fun sanitizeError(msg: String?): String {
        if (msg.isNullOrBlank()) return "unknown error"
        return msg
            .replace(Regex("https?://[^\\s\"']*googlevideo\\.com[^\\s\"']*"), "[redacted-stream-url]")
            .replace(Regex("(Authorization|Cookie):\\s*[^\\r\\n]+", RegexOption.IGNORE_CASE), "$1: [redacted]")
            .take(260)
    }
}
