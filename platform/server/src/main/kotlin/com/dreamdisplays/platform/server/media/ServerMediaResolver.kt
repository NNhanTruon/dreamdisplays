package com.dreamdisplays.platform.server.media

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
import com.dreamdisplays.media.source.youtube.binary.YtDlpBinary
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
 * Reuses Dream Displays' `:media:source` resolver chain (`NewPipeResolver`, `YtDlpResolver`,
 * `DirectStreamResolver`, and platform extractors) on the Paper hosting server to obtain direct
 * playable media stream URLs without downloading complete files.
 */
@PaperOnly
@NullMarked
object ServerMediaResolver {
    private val logger = LoggerFactory.getLogger(javaClass)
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
                    logger.warn("Failed to sync YouTube cookies file {}: {}", src, e.message)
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
        val resolved: ResolvedMedia = runCatching { registry.resolve(source) }.getOrElse { primaryErr ->
            if (source is MediaSource.YouTube) {
                resolveNewPipeFallback(rawUrl) ?: throw primaryErr
            } else {
                throw primaryErr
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
            ?: error("No playable stream returned for $rawUrl")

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

    private fun resolveNewPipeFallback(rawUrl: String): ResolvedMedia? {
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
}
