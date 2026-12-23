package com.mochyy.mochymusic.bettercue

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.mochyy.mochymusic.backend.ExtendedMetadataBackend
import com.mochyy.mochymusic.constants.PauseListenHistoryKey
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.extensions.isAutoplay
import com.mochyy.mochymusic.extensions.isManualQueued
import com.mochyy.mochymusic.extensions.metadata
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.utils.OfflineMode
import com.mochyy.mochymusic.utils.dataStore
import com.mochyy.mochymusic.utils.get
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Observes Media3 player lifecycle events and records implicit listening feedback
 * 100% locally in Room (`listening_signals`). Respects [PauseListenHistoryKey].
 */
@Singleton
class TelemetryCollector @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: MusicDatabase,
    private val signalDao: ListeningSignalDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Any()
    private val insertsSincePrune = AtomicInteger(0)

    private val artistGenreCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 128
    }

    private var activeSession: ActiveSession? = null

    private data class ActiveSession(
        val songId: String,
        val artistIds: List<String>,
        val artistNames: List<String>,
        var durationMs: Long,
        val isManualPick: Boolean,
        var accumulatedPlayMs: Long = 0L,
        var playingSinceElapsedMs: Long = 0L,
        val startedWallMs: Long = System.currentTimeMillis(),
    )

    fun onMediaItemTransition(
        newItem: MediaItem?,
        reason: Int,
        isPlaying: Boolean,
        durationMs: Long,
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val completed: FinishedSession?

        synchronized(sessionLock) {
            completed = finishCurrentLocked(
                nowElapsed = nowElapsed,
                nowWall = nowWall,
                reason = reason,
                naturalCompletion = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
            )
            activeSession = newItem?.let { item ->
                buildSession(
                    mediaId = item.mediaId,
                    metadata = item.metadata,
                    durationMs = durationMs,
                    isManualPick = !item.isAutoplay && (
                        item.isManualQueued ||
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ||
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                        ),
                    isPlaying = isPlaying,
                    nowElapsed = nowElapsed,
                    nowWall = nowWall,
                )
            }
        }

        completed?.let(::persistAsync)
    }

    fun onPlayingChanged(
        isPlaying: Boolean,
        currentItem: MediaMetadata?,
        durationMs: Long,
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        synchronized(sessionLock) {
            val current = activeSession
            if (current != null && currentItem != null && current.songId == currentItem.id) {
                if (durationMs > 0L && current.durationMs <= 0L) {
                    current.durationMs = durationMs
                }
                if (isPlaying) {
                    if (current.playingSinceElapsedMs == 0L) {
                        current.playingSinceElapsedMs = nowElapsed
                    }
                } else {
                    flushRunningTimeLocked(current, nowElapsed)
                }
            } else if (isPlaying && currentItem != null) {
                activeSession = buildSession(
                    mediaId = currentItem.id,
                    metadata = currentItem,
                    durationMs = durationMs,
                    isManualPick = false,
                    isPlaying = true,
                    nowElapsed = nowElapsed,
                    nowWall = System.currentTimeMillis(),
                )
            } else if (!isPlaying && current != null) {
                flushRunningTimeLocked(current, nowElapsed)
            }
        }
    }

    fun onPlaybackEnded() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val completed = synchronized(sessionLock) {
            finishCurrentLocked(
                nowElapsed = nowElapsed,
                nowWall = nowWall,
                reason = Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                naturalCompletion = true,
            )
        }
        completed?.let(::persistAsync)
    }

    fun onServiceStop() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val completed = synchronized(sessionLock) {
            finishCurrentLocked(
                nowElapsed = nowElapsed,
                nowWall = nowWall,
                reason = null,
                naturalCompletion = false,
            )
        }
        completed?.let(::persistAsync)
    }

    private fun buildSession(
        mediaId: String,
        metadata: MediaMetadata?,
        durationMs: Long,
        isManualPick: Boolean,
        isPlaying: Boolean,
        nowElapsed: Long,
        nowWall: Long,
    ): ActiveSession? {
        val cleanId = mediaId.trim()
        if (cleanId.isEmpty()) return null
        val resolvedDuration = when {
            durationMs > 0L -> durationMs
            metadata != null && metadata.duration > 0 -> metadata.duration * 1000L
            else -> 0L
        }
        return ActiveSession(
            songId = cleanId,
            artistIds = metadata?.artists.orEmpty().mapNotNull { it.id?.trim()?.takeIf(String::isNotEmpty) },
            artistNames = metadata?.artists.orEmpty().map { it.name.trim() }.filter(String::isNotEmpty),
            durationMs = resolvedDuration,
            isManualPick = isManualPick,
            playingSinceElapsedMs = if (isPlaying) nowElapsed else 0L,
            startedWallMs = nowWall,
        )
    }

    private fun flushRunningTimeLocked(session: ActiveSession, nowElapsed: Long) {
        if (session.playingSinceElapsedMs > 0L) {
            val delta = (nowElapsed - session.playingSinceElapsedMs).coerceAtLeast(0L)
            session.accumulatedPlayMs += delta
            session.playingSinceElapsedMs = 0L
        }
    }

    private fun finishCurrentLocked(
        nowElapsed: Long,
        nowWall: Long,
        reason: Int?,
        naturalCompletion: Boolean,
    ): FinishedSession? {
        val session = activeSession ?: return null
        activeSession = null
        flushRunningTimeLocked(session, nowElapsed)

        val playedMs = session.accumulatedPlayMs
        val isManualSkip = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK

        val shouldRecord = when {
            naturalCompletion && playedMs >= MIN_AUTO_RECORD_MS -> true
            isManualSkip && playedMs >= MIN_SKIP_RECORD_MS -> true
            playedMs >= MIN_PASSIVE_RECORD_MS -> true
            else -> false
        }
        if (!shouldRecord) return null

        val completionRatio = when {
            naturalCompletion -> 1.0f
            session.durationMs > 0L -> (playedMs.toFloat() / session.durationMs.toFloat()).coerceIn(0f, 1f)
            else -> (playedMs.toFloat() / FALLBACK_DURATION_MS.toFloat()).coerceIn(0f, 1f)
        }
        val isEarlySkip = isManualSkip && (playedMs < EARLY_SKIP_MS || completionRatio < EARLY_SKIP_RATIO)

        return FinishedSession(
            songId = session.songId,
            artistIds = session.artistIds,
            artistNames = session.artistNames,
            completionRatio = completionRatio,
            isEarlySkip = isEarlySkip,
            isManualPick = session.isManualPick,
            timestamp = nowWall,
            timeBucket = TimeBucket.fromTimestamp(nowWall),
        )
    }

    private data class FinishedSession(
        val songId: String,
        val artistIds: List<String>,
        val artistNames: List<String>,
        val completionRatio: Float,
        val isEarlySkip: Boolean,
        val isManualPick: Boolean,
        val timestamp: Long,
        val timeBucket: TimeBucket,
    )

    private fun persistAsync(finished: FinishedSession) {
        scope.launch {
            runCatching {
                if (context.dataStore.get(PauseListenHistoryKey, false)) return@launch
                val genres = resolveGenres(finished.songId, finished.artistNames.firstOrNull())
                signalDao.insert(
                    ListeningSignalEntity(
                        songId = finished.songId,
                        artistIds = encodeDelimited(finished.artistIds),
                        artistNames = encodeDelimited(finished.artistNames),
                        genres = encodeDelimited(genres),
                        completionRatio = finished.completionRatio,
                        isEarlySkip = finished.isEarlySkip,
                        isManualPick = finished.isManualPick,
                        timestamp = finished.timestamp,
                        timeBucket = finished.timeBucket.name,
                    ),
                )
                if (insertsSincePrune.incrementAndGet() >= PRUNE_EVERY_INSERTS) {
                    insertsSincePrune.set(0)
                    val cutoff = System.currentTimeMillis() - RETENTION_MS
                    signalDao.pruneOlderThan(cutoff)
                }
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed to record BetterCue listening signal for %s", finished.songId)
            }
        }
    }

    private suspend fun resolveGenres(songId: String, primaryArtistName: String?): List<String> {
        val localGenre = runCatching {
            database.song(songId).firstOrNull()?.song?.genre
        }.getOrNull()
        normalizeGenre(localGenre)?.let { return listOf(it) }

        val artist = primaryArtistName?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val cacheKey = artist.lowercase()
        synchronized(artistGenreCache) {
            artistGenreCache[cacheKey]?.let { cached ->
                return if (cached.isNotEmpty()) listOf(cached) else emptyList()
            }
        }

        if (OfflineMode.isOn || ExtendedMetadataBackend.providers.isEmpty()) return emptyList()
        val fetched = runCatching {
            normalizeGenre(ExtendedMetadataBackend.artistGenre(artist))
        }.getOrNull()

        synchronized(artistGenreCache) {
            artistGenreCache[cacheKey] = fetched.orEmpty()
        }
        return fetched?.let(::listOf).orEmpty()
    }

    companion object {
        private const val TAG = "BetterCueTelemetry"
        const val EARLY_SKIP_MS = 20_000L
        const val EARLY_SKIP_RATIO = 0.15f
        private const val MIN_SKIP_RECORD_MS = 500L
        private const val MIN_AUTO_RECORD_MS = 1_000L
        private const val MIN_PASSIVE_RECORD_MS = 3_000L
        private const val FALLBACK_DURATION_MS = 180_000L
        private const val PRUNE_EVERY_INSERTS = 50
        private const val RETENTION_MS = 180L * 24L * 60L * 60L * 1000L
    }
}
