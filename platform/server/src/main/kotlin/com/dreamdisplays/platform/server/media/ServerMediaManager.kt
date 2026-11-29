package com.dreamdisplays.platform.server.media

import com.dreamdisplays.api.media.source.MediaSource
import com.dreamdisplays.api.playback.model.PlaybackAction
import com.dreamdisplays.api.playback.model.PlaybackMode
import com.dreamdisplays.platform.server.MediaSection
import com.dreamdisplays.platform.server.PaperServer
import com.dreamdisplays.platform.server.datatypes.display.PaperDisplayData
import com.dreamdisplays.platform.server.managers.DisplayManager
import com.dreamdisplays.platform.server.meta.Scheduler
import com.dreamdisplays.platform.server.meta.Scheduler.runAsync
import com.dreamdisplays.platform.server.playback.TimelineManager
import com.dreamdisplays.platform.server.utils.PlatformUtil
import com.dreamdisplays.platform.server.utils.net.V2PlayerTracker
import io.github.arnodoelinger.platformweaver.PaperOnly
import org.bukkit.entity.Player
import org.jspecify.annotations.NullMarked
import org.slf4j.LoggerFactory
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates host-side FFmpeg decoding sessions across all Paper displays, enforcing concurrency
 * limits, idle suspension when no viewers are nearby, and clean teardown on shutdown.
 */
@PaperOnly
@NullMarked
object ServerMediaManager {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val sessions = ConcurrentHashMap<UUID, ServerMediaSession>()

    fun init() {
        ServerFFmpegManager.init(PaperServer.config.media)
        if (ServerFFmpegManager.isReady) {
            runAsync { ServerMediaResolver.warmUp() }
        }
    }

    fun reload() {
        ServerFFmpegManager.init(PaperServer.config.media)
        ServerMediaResolver.syncConfig()
        if (!ServerFFmpegManager.isReady) {
            shutdownAll("Server FFmpeg disabled after reload")
        }
    }

    fun getSession(displayId: UUID): ServerMediaSession? = sessions[displayId]

    /** True when [url] should be decoded on the hosting server for clients supporting server streams. */
    fun shouldDecodeOnServer(url: String): Boolean {
        if (url.isBlank() || !ServerFFmpegManager.isReady) return false
        return when (PaperServer.config.media.mode) {
            MediaSection.DecodingMode.CLIENT -> false
            MediaSection.DecodingMode.SERVER_ALL -> true
            MediaSection.DecodingMode.SERVER_YOUTUBE -> MediaSource.from(url) is MediaSource.YouTube
        }
    }

    /** True if [player] advertised `supportsServerStream` in its v2 handshake and [url] uses server decoding. */
    fun isServerDecodedForPlayer(playerId: UUID, url: String): Boolean {
        if (!shouldDecodeOnServer(url)) return false
        return V2PlayerTracker.helloOf(playerId)?.supportsServerStream == true
    }

    fun isServerDecodedDisplay(displayId: UUID): Boolean {
        val d = DisplayManager.getDisplayData(displayId) ?: return false
        return shouldDecodeOnServer(d.url)
    }

    /** Starts or restarts server decoding when a display's video URL or language changes. */
    fun onVideoChanged(display: PaperDisplayData) {
        if (!shouldDecodeOnServer(display.url)) {
            stopDisplay(display.id)
            return
        }
        val streamViewers = eligibleNearbyViewers(display)
        if (streamViewers.isEmpty()) {
            // Keep clean until a server-stream-capable viewer is actually in range.
            stopDisplay(display.id)
            return
        }
        val session = obtainSession(display)
        session.updateViewers(streamViewers)
        session.startOrSeek(0L, startPaused = false, forceReResolve = false)
    }

    /** Handles Play / Pause / Seek / Restart for a server-decoded display. */
    fun onPlaybackCommand(display: PaperDisplayData, action: PlaybackAction, positionMs: Long) {
        if (!shouldDecodeOnServer(display.url)) return
        val session = sessions[display.id] ?: obtainSession(display)
        session.updateViewers(eligibleNearbyViewers(display))
        when (action) {
            PlaybackAction.PLAY -> session.setPaused(false, if (display.mode == PlaybackMode.LOCAL) null else positionMs)
            PlaybackAction.PAUSE -> session.setPaused(true, if (display.mode == PlaybackMode.LOCAL) null else positionMs)
            PlaybackAction.SEEK -> session.startOrSeek(positionMs, startPaused = session.paused, forceReResolve = false)
            PlaybackAction.RESTART -> session.startOrSeek(0L, startPaused = false, forceReResolve = false)
        }
    }

    /** Syncs viewer membership and starts suspended/new sessions when a capable viewer enters range. */
    fun ensureViewersForDisplay(display: PaperDisplayData, players: List<Player>) {
        if (!shouldDecodeOnServer(display.url)) return
        val eligible = players
            .filter { V2PlayerTracker.helloOf(it.uniqueId)?.supportsServerStream == true }
            .mapTo(HashSet()) { it.uniqueId }
        if (eligible.isEmpty()) return

        val existing = sessions[display.id]
        if (existing != null) {
            existing.updateViewers(eligible)
            if (existing.isSuspendedIdle()) {
                enforceConcurrencyLimit(excluding = display.id)
                existing.startOrSeek(existing.lastPositionMs, startPaused = false, forceReResolve = false)
            }
            return
        }

        val session = obtainSession(display)
        session.updateViewers(eligible)
        session.startOrSeek(0L, startPaused = false, forceReResolve = false)
    }

    /** Stops and removes any active FFmpeg session for [displayId]. */
    fun stopDisplay(displayId: UUID, reason: String = "") {
        sessions.remove(displayId)?.stop(reason)
    }

    /** Called every 1s by [SchedulerRegistrar]: updates viewers and idles out unviewed FFmpeg processes. */
    fun tick() {
        if (sessions.isEmpty()) return
        val idleGraceNs = PaperServer.config.media.idle_stop_seconds * 1_000_000_000L
        val now = System.nanoTime()

        for ((id, session) in sessions.entries.toList()) {
            val display = DisplayManager.getDisplayData(id) as? PaperDisplayData
            if (display == null || !shouldDecodeOnServer(display.url)) {
                stopDisplay(id)
                continue
            }
            val viewers = eligibleNearbyViewers(display)
            session.updateViewers(viewers)
            if (viewers.isEmpty() && session.isActivelyDecoding() &&
                now - session.lastActiveViewerNanos >= idleGraceNs
            ) {
                logger.debug("Suspending idle FFmpeg session {} (0 nearby viewers).", id)
                session.suspendForIdle()
            }
        }
    }

    fun activeSessionCount(): Int = sessions.values.count { it.isActivelyDecoding() }

    fun shutdownAll(reason: String = "Server shutting down") {
        sessions.keys.toList().forEach { id ->
            sessions.remove(id)?.stop(reason)
        }
    }

    private fun obtainSession(display: PaperDisplayData): ServerMediaSession {
        sessions[display.id]?.let { existing ->
            if (existing.url == display.url && existing.lang == display.lang) {
                return existing
            }
            sessions.remove(display.id)?.stop("")
        }
        enforceConcurrencyLimit(excluding = display.id)
        val created = ServerMediaSession(
            displayId = display.id,
            url = display.url,
            lang = display.lang,
            displayWidthBlocks = display.width,
            displayHeightBlocks = display.height,
            qualityCap = display.qualityCap,
            onDurationKnown = { id, durMs ->
                val d = DisplayManager.getDisplayData(id) ?: return@ServerMediaSession
                if ((d.duration ?: 0L) <= 0L && durMs > 0L) {
                    d.duration = durMs * 1_000_000L
                    TimelineManager.onServerDurationResolved(d, durMs)
                }
            },
        )
        sessions[display.id] = created
        return created
    }

    private fun enforceConcurrencyLimit(excluding: UUID) {
        val limit = PaperServer.config.media.max_concurrent_streams.coerceAtLeast(1)
        val activeOthers = sessions.values
            .filter { it.displayId != excluding && it.isActivelyDecoding() }
            .sortedBy { it.lastActivityNanos() }
        var over = activeOthers.size - (limit - 1)
        var idx = 0
        while (over > 0 && idx < activeOthers.size) {
            val victim = activeOthers[idx++]
            logger.info("Stopping oldest FFmpeg session {} to honor max_concurrent_streams={}.", victim.displayId, limit)
            sessions.remove(victim.displayId)?.stop("Stopped: server concurrent stream limit ($limit) reached.")
            over--
        }
    }

    private fun eligibleNearbyViewers(display: PaperDisplayData): Set<UUID> {
        val ids = if (PlatformUtil.isFolia) {
            DisplayManager.getTrackedNearbyPlayerIds(display)
        } else {
            DisplayManager.getReceivers(display).map { it.uniqueId }
        }
        return ids.filterTo(HashSet()) { V2PlayerTracker.helloOf(it)?.supportsServerStream == true }
    }
}
