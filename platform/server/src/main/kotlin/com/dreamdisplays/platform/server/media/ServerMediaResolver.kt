package com.dreamdisplays.platform.server.media

import com.dreamdisplays.api.media.source.MediaSource
import com.dreamdisplays.api.media.source.ResolvedMedia
import com.dreamdisplays.api.media.stream.MediaStream
import com.dreamdisplays.api.media.stream.StreamPreferences
import com.dreamdisplays.media.source.DefaultMediaResolverProvider
import com.dreamdisplays.media.source.DefaultMediaResolverRegistry
import com.dreamdisplays.media.source.DefaultStreamSelector
import com.dreamdisplays.media.source.youtube.NewPipeResolver
import com.dreamdisplays.media.source.youtube.YtDlp
import io.github.arnodoelinger.platformweaver.PaperOnly
import org.jspecify.annotations.NullMarked
import org.slf4j.LoggerFactory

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
        runCatching { NewPipeResolver.ensureInitialized() }
            .onFailure { logger.debug("NewPipe server warmup failed: {}", it.message) }
    }

    /** Drops cached resolutions for [rawUrl] so the next resolve fetches fresh YouTube direct URLs. */
    fun invalidate(rawUrl: String) {
        runCatching { NewPipeResolver.invalidate(rawUrl) }
        runCatching { YtDlp.invalidateCache(rawUrl) }
    }

    /** Resolves [rawUrl] and selects video <= [maxHeight] + preferred audio language [lang]. */
    fun resolve(rawUrl: String, lang: String, maxHeight: Int): ResolvedStreams {
        val source = MediaSource.from(rawUrl)
        val resolved: ResolvedMedia = registry.resolve(source)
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
}
