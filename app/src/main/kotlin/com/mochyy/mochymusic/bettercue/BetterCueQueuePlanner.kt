package com.mochyy.mochymusic.bettercue

import android.content.Context
import androidx.media3.common.MediaItem
import com.mochyy.mochymusic.constants.BetterCueEnabledKey
import com.mochyy.mochymusic.constants.BetterCueExplorationKey
import com.mochyy.mochymusic.constants.BetterCuePenalizeEarlySkipsKey
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.utils.dataStore
import com.mochyy.mochymusic.utils.get
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Pure descriptor used by [BetterCueQueuePlanner.selectAndInterleave] so queue balancing
 * logic can be unit-tested on the JVM without constructing Android Media3 objects.
 */
data class PlannerCandidate<T>(
    val payload: T,
    val songId: String,
    val artistKeys: List<String>,
    val genres: List<String>,
    val tier: CandidateTier,
    val baseQuality: Double = 1.0,
)

/**
 * Orchestrates BetterCue's local recommendation pipeline for Up Next and Start Radio.
 * Falls back cleanly (returning an empty list) when disabled or when there is insufficient
 * local listening history.
 */
@Singleton
class BetterCueQueuePlanner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val signalDao: ListeningSignalDao,
    private val affinityEngine: AffinityEngine,
    private val discoveryFetcher: DiscoveryFetcher,
) {
    suspend fun planNextBatch(
        seed: MediaMetadata?,
        keep: (List<MediaItem>) -> List<MediaItem>,
        batchSize: Int = DEFAULT_BATCH_SIZE,
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val enabled = context.dataStore.get(BetterCueEnabledKey, true)
        if (!enabled) return@withContext emptyList()

        val exploration = context.dataStore
            .get(BetterCueExplorationKey, BetterCueSettings.DEFAULT_EXPLORATION)
            .coerceIn(0f, 1f)
        val penalizeEarlySkips = context.dataStore.get(BetterCuePenalizeEarlySkipsKey, true)

        val nowMs = System.currentTimeMillis()
        val recentSignals = runCatching {
            signalDao.getRecentSignals(nowMs - SIGNAL_WINDOW_MS, MAX_SIGNALS_LOADED)
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed to load listening signals for BetterCue")
        }.getOrDefault(emptyList())

        if (recentSignals.size < MIN_SIGNALS_FOR_PLANNING) {
            return@withContext emptyList()
        }

        val currentBucket = TimeBucket.fromTimestamp(nowMs)
        val profile = affinityEngine.buildProfile(
            signals = recentSignals,
            nowMs = nowMs,
            targetBucket = currentBucket,
            penalizeEarlySkips = penalizeEarlySkips,
        )

        val heardSongIds = runCatching { signalDao.getAllHeardSongIds().toSet() }
            .getOrDefault(profile.heardSongIds)

        val rawCandidates = discoveryFetcher.fetchCandidates(
            seed = seed,
            profile = profile,
            heardSongIds = heardSongIds,
        )
        if (rawCandidates.isEmpty()) return@withContext emptyList()

        val allowedIds = keep(rawCandidates.map { it.mediaItem })
            .asSequence()
            .map { it.mediaId }
            .toHashSet()

        val filtered = rawCandidates
            .filter { it.songId in allowedIds }
            .map {
                PlannerCandidate(
                    payload = it.mediaItem,
                    songId = it.songId,
                    artistKeys = it.artistKeys,
                    genres = it.genres,
                    tier = it.tier,
                    baseQuality = it.baseQuality,
                )
            }
        if (filtered.isEmpty()) return@withContext emptyList()

        selectAndInterleave(
            candidates = filtered,
            profile = profile,
            exploration = exploration,
            penalizeEarlySkips = penalizeEarlySkips,
            batchSize = batchSize,
            affinityEngine = affinityEngine,
        )
    }

    companion object {
        private const val TAG = "BetterCuePlanner"
        const val DEFAULT_BATCH_SIZE = 20
        const val MIN_SIGNALS_FOR_PLANNING = 5
        private const val SIGNAL_WINDOW_MS = 90L * 24L * 60L * 60L * 1000L
        private const val MAX_SIGNALS_LOADED = 2000
        private const val MAX_SONGS_PER_ARTIST_IN_BATCH = 2

        /**
         * Piecewise linear mapping anchored at:
         * - 0.00 -> 100% comfort / 0% deepening / 0% discovery
         * - 0.35 -> 65% comfort / 20% deepening / 15% discovery (default balanced mode)
         * - 1.00 -> 0% comfort / 0% deepening / 100% discovery
         */
        fun computeTierMix(exploration: Float): TierMix {
            val e = exploration.coerceIn(0f, 1f)
            return if (e <= BetterCueSettings.DEFAULT_EXPLORATION) {
                val t = e / BetterCueSettings.DEFAULT_EXPLORATION
                TierMix(
                    comfort = 1f - 0.35f * t,
                    deepening = 0.20f * t,
                    discovery = 0.15f * t,
                )
            } else {
                val t = (e - BetterCueSettings.DEFAULT_EXPLORATION) / (1f - BetterCueSettings.DEFAULT_EXPLORATION)
                TierMix(
                    comfort = 0.65f * (1f - t),
                    deepening = 0.20f * (1f - t),
                    discovery = 0.15f + 0.85f * t,
                )
            }
        }

        internal fun computeSlotCounts(mix: TierMix, batchSize: Int): Map<CandidateTier, Int> {
            if (batchSize <= 0) return emptyMap()
            val rawComfort = mix.comfort * batchSize
            val rawDeepening = mix.deepening * batchSize
            val rawDiscovery = mix.discovery * batchSize

            var comfort = rawComfort.roundToInt()
            var deepening = rawDeepening.roundToInt()
            var discovery = rawDiscovery.roundToInt()

            var diff = batchSize - (comfort + deepening + discovery)
            if (diff != 0) {
                val remainders = listOf(
                    CandidateTier.COMFORT to (rawComfort - comfort),
                    CandidateTier.DEEPENING to (rawDeepening - deepening),
                    CandidateTier.DISCOVERY to (rawDiscovery - discovery),
                )
                val order = if (diff > 0) remainders.sortedByDescending { it.second } else remainders.sortedBy { it.second }
                var idx = 0
                while (diff != 0) {
                    val tier = order[idx % order.size].first
                    if (diff > 0) {
                        when (tier) {
                            CandidateTier.COMFORT -> comfort++
                            CandidateTier.DEEPENING -> deepening++
                            CandidateTier.DISCOVERY -> discovery++
                        }
                        diff--
                    } else {
                        val changed = when (tier) {
                            CandidateTier.COMFORT -> if (comfort > 0) { comfort--; true } else false
                            CandidateTier.DEEPENING -> if (deepening > 0) { deepening--; true } else false
                            CandidateTier.DISCOVERY -> if (discovery > 0) { discovery--; true } else false
                        }
                        if (changed) diff++
                    }
                    idx++
                }
            }
            return mapOf(
                CandidateTier.COMFORT to comfort.coerceAtLeast(0),
                CandidateTier.DEEPENING to deepening.coerceAtLeast(0),
                CandidateTier.DISCOVERY to discovery.coerceAtLeast(0),
            )
        }

        fun <T> selectAndInterleave(
            candidates: List<PlannerCandidate<T>>,
            profile: AffinityEngine.AffinityProfile,
            exploration: Float,
            penalizeEarlySkips: Boolean,
            batchSize: Int = DEFAULT_BATCH_SIZE,
            affinityEngine: AffinityEngine = AffinityEngine(),
            random: Random? = Random.Default,
        ): List<T> {
            if (candidates.isEmpty() || batchSize <= 0) return emptyList()

            val targetCount = minOf(batchSize, candidates.size)
            val targets = computeSlotCounts(computeTierMix(exploration), targetCount).toMutableMap()

            val scoredByTier: Map<CandidateTier, MutableList<Pair<PlannerCandidate<T>, Double>>> =
                candidates
                    .distinctBy { it.songId }
                    .groupBy { it.tier }
                    .mapValues { (_, list) ->
                        list.map { candidate ->
                            val score = affinityEngine.scoreCandidate(
                                songId = candidate.songId,
                                artistKeys = candidate.artistKeys,
                                genres = candidate.genres,
                                tier = candidate.tier,
                                baseQuality = candidate.baseQuality,
                                profile = profile,
                                penalizeEarlySkips = penalizeEarlySkips,
                            )
                            val jitter = random?.let { (it.nextDouble() - 0.5) * 0.08 } ?: 0.0
                            candidate to (score + jitter)
                        }.sortedByDescending { it.second }.toMutableList()
                    }

            val selectedByTier = LinkedHashMap<CandidateTier, MutableList<PlannerCandidate<T>>>().apply {
                put(CandidateTier.COMFORT, ArrayList())
                put(CandidateTier.DEEPENING, ArrayList())
                put(CandidateTier.DISCOVERY, ArrayList())
            }
            val artistUsage = HashMap<String, Int>()

            fun takeFromTier(tier: CandidateTier, quota: Int, respectArtistCap: Boolean): Int {
                val pool = scoredByTier[tier] ?: return 0
                var taken = 0
                val iter = pool.iterator()
                while (iter.hasNext() && taken < quota) {
                    val item = iter.next().first
                    val primaryArtist = item.artistKeys.firstOrNull()
                    if (respectArtistCap && primaryArtist != null && (artistUsage[primaryArtist] ?: 0) >= MAX_SONGS_PER_ARTIST_IN_BATCH) {
                        continue
                    }
                    selectedByTier.getValue(tier) += item
                    iter.remove()
                    if (primaryArtist != null) {
                        artistUsage[primaryArtist] = (artistUsage[primaryArtist] ?: 0) + 1
                    }
                    taken++
                }
                return taken
            }

            // First pass: fill each tier respecting per-artist cap.
            var remaining = 0
            for (tier in listOf(CandidateTier.COMFORT, CandidateTier.DEEPENING, CandidateTier.DISCOVERY)) {
                val quota = targets[tier] ?: 0
                val taken = takeFromTier(tier, quota, respectArtistCap = true)
                remaining += (quota - taken)
            }

            // Second pass: redistribute unfilled slots by tier proximity (still preferring artist cap).
            if (remaining > 0) {
                for (tier in fallbackOrderFor(exploration)) {
                    if (remaining <= 0) break
                    remaining -= takeFromTier(tier, remaining, respectArtistCap = true)
                }
            }

            // Final pass: if still short (very small artist pool), lift the per-artist cap.
            if (remaining > 0) {
                for (tier in fallbackOrderFor(exploration)) {
                    if (remaining <= 0) break
                    remaining -= takeFromTier(tier, remaining, respectArtistCap = false)
                }
            }

            // Interleave tiers evenly and avoid placing the same primary artist back-to-back.
            return interleaveEvenly(selectedByTier, targetCount)
        }

        private fun fallbackOrderFor(exploration: Float): List<CandidateTier> = when {
            exploration >= 0.7f -> listOf(CandidateTier.DISCOVERY, CandidateTier.DEEPENING, CandidateTier.COMFORT)
            exploration <= 0.15f -> listOf(CandidateTier.COMFORT, CandidateTier.DEEPENING, CandidateTier.DISCOVERY)
            else -> listOf(CandidateTier.DEEPENING, CandidateTier.COMFORT, CandidateTier.DISCOVERY)
        }

        private fun <T> interleaveEvenly(
            selectedByTier: Map<CandidateTier, MutableList<PlannerCandidate<T>>>,
            targetCount: Int,
        ): List<T> {
            val queues = selectedByTier.values
                .filter { it.isNotEmpty() }
                .map { it.size.toDouble() to it.toMutableList() }
            val result = ArrayList<T>(targetCount)
            val chosenMeta = ArrayList<PlannerCandidate<T>>(targetCount)

            while (chosenMeta.size < targetCount && queues.any { it.second.isNotEmpty() }) {
                val lastArtist = chosenMeta.lastOrNull()?.artistKeys?.firstOrNull()
                // Prefer the tier with the largest remaining fraction so mixes stay evenly spaced across the batch.
                val orderedQueues = queues
                    .filter { it.second.isNotEmpty() }
                    .sortedByDescending { (initialSize, list) -> list.size.toDouble() / initialSize }

                var pickedQueue: MutableList<PlannerCandidate<T>>? = null
                var pickedIndex = 0
                for ((_, q) in orderedQueues) {
                    val idx = q.indexOfFirst { it.artistKeys.firstOrNull() != lastArtist }
                    if (idx >= 0) {
                        pickedQueue = q
                        pickedIndex = idx
                        break
                    }
                }
                if (pickedQueue == null) {
                    pickedQueue = orderedQueues.first().second
                    pickedIndex = 0
                }
                val next = pickedQueue.removeAt(pickedIndex)
                chosenMeta += next
                result += next.payload
            }
            return result
        }
    }
}
