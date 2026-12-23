package com.mochyy.mochymusic.bettercue

import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.exp
import kotlin.math.ln

/**
 * Pure local affinity & time-decay engine. Computes scores for artists, genres, and songs
 * weighted toward recent listens and the current time-of-day bucket while penalizing
 * repeated early skips and applying recency cooldowns to prevent repetitive loops.
 */
@Singleton
class AffinityEngine @Inject constructor() {

    data class AffinityProfile(
        val targetBucket: TimeBucket,
        val artistScores: Map<String, Double> = emptyMap(),
        val artistIdByKey: Map<String, String> = emptyMap(),
        val artistNameByKey: Map<String, String> = emptyMap(),
        val genreScores: Map<String, Double> = emptyMap(),
        val songScores: Map<String, Double> = emptyMap(),
        val songCooldownMultiplier: Map<String, Double> = emptyMap(),
        val artistCooldownMultiplier: Map<String, Double> = emptyMap(),
        val earlySkipCountBySong: Map<String, Int> = emptyMap(),
        val earlySkipCountByArtist: Map<String, Int> = emptyMap(),
        val heardSongIds: Set<String> = emptySet(),
        val heardArtistKeys: Set<String> = emptySet(),
    ) {
        fun topArtistKeys(limit: Int): List<String> =
            artistScores.entries
                .asSequence()
                .filter { it.value > 0.0 }
                .sortedByDescending { it.value }
                .take(limit)
                .map { it.key }
                .toList()

        fun topGenres(limit: Int): List<String> =
            genreScores.entries
                .asSequence()
                .filter { it.value > 0.0 }
                .sortedByDescending { it.value }
                .take(limit)
                .map { it.key }
                .toList()
    }

    fun buildProfile(
        signals: List<ListeningSignalEntity>,
        nowMs: Long,
        targetBucket: TimeBucket,
        penalizeEarlySkips: Boolean,
    ): AffinityProfile {
        if (signals.isEmpty()) {
            return AffinityProfile(targetBucket = targetBucket)
        }

        val artistScores = HashMap<String, Double>()
        val artistIdByKey = HashMap<String, String>()
        val artistNameByKey = HashMap<String, String>()
        val genreScores = HashMap<String, Double>()
        val songScores = HashMap<String, Double>()
        val lastSongPlayMs = HashMap<String, Long>()
        val lastArtistPlayMs = HashMap<String, Long>()
        val earlySkipCountBySong = HashMap<String, Int>()
        val earlySkipCountByArtist = HashMap<String, Int>()
        val heardSongIds = HashSet<String>()
        val heardArtistKeys = HashSet<String>()

        for (signal in signals) {
            val ageMs = (nowMs - signal.timestamp).coerceAtLeast(0L)
            val decay = exponentialDecay(ageMs)
            val bucketWeight = TimeBucket.fromStorage(signal.timeBucket).proximityTo(targetBucket)

            val rawWeight = if (signal.isEarlySkip) {
                if (penalizeEarlySkips) EARLY_SKIP_BASE_WEIGHT else MILD_SKIP_WEIGHT
            } else {
                val completion = signal.completionRatio.coerceIn(0f, 1f).toDouble()
                val base = 0.25 + 1.25 * completion
                if (signal.isManualPick) base * MANUAL_PICK_BOOST else base
            }
            val weighted = rawWeight * decay * bucketWeight

            heardSongIds += signal.songId
            songScores[signal.songId] = (songScores[signal.songId] ?: 0.0) + weighted
            if (signal.timestamp > (lastSongPlayMs[signal.songId] ?: 0L)) {
                lastSongPlayMs[signal.songId] = signal.timestamp
            }
            if (signal.isEarlySkip) {
                earlySkipCountBySong[signal.songId] = (earlySkipCountBySong[signal.songId] ?: 0) + 1
            }

            val ids = decodeDelimited(signal.artistIds)
            val names = decodeDelimited(signal.artistNames)
            val artistKeys = resolveArtistKeys(ids, names, artistIdByKey, artistNameByKey)

            for (key in artistKeys) {
                heardArtistKeys += key
                artistScores[key] = (artistScores[key] ?: 0.0) + weighted
                if (signal.timestamp > (lastArtistPlayMs[key] ?: 0L)) {
                    lastArtistPlayMs[key] = signal.timestamp
                }
                if (signal.isEarlySkip) {
                    earlySkipCountByArtist[key] = (earlySkipCountByArtist[key] ?: 0) + 1
                }
            }

            val genres = decodeDelimited(signal.genres)
            for (genre in genres) {
                genreScores[genre] = (genreScores[genre] ?: 0.0) + weighted * GENRE_SIGNAL_FACTOR
            }
        }

        // Apply escalating penalties when early skips happen repeatedly on the same song or artist.
        if (penalizeEarlySkips) {
            for ((songId, count) in earlySkipCountBySong) {
                if (count >= 2) {
                    songScores[songId] = (songScores[songId] ?: 0.0) - REPEAT_SKIP_PENALTY * (count - 1)
                }
            }
            for ((artistKey, count) in earlySkipCountByArtist) {
                if (count >= 2) {
                    artistScores[artistKey] = (artistScores[artistKey] ?: 0.0) - REPEAT_SKIP_PENALTY * (count - 1)
                }
            }
        }

        val songCooldown = lastSongPlayMs.mapValues { (_, ts) ->
            songCooldownMultiplier(nowMs - ts)
        }
        val artistCooldown = lastArtistPlayMs.mapValues { (_, ts) ->
            artistCooldownMultiplier(nowMs - ts)
        }

        return AffinityProfile(
            targetBucket = targetBucket,
            artistScores = artistScores,
            artistIdByKey = artistIdByKey,
            artistNameByKey = artistNameByKey,
            genreScores = genreScores,
            songScores = songScores,
            songCooldownMultiplier = songCooldown,
            artistCooldownMultiplier = artistCooldown,
            earlySkipCountBySong = earlySkipCountBySong,
            earlySkipCountByArtist = earlySkipCountByArtist,
            heardSongIds = heardSongIds,
            heardArtistKeys = heardArtistKeys,
        )
    }

    fun scoreCandidate(
        songId: String,
        artistKeys: List<String>,
        genres: List<String>,
        tier: CandidateTier,
        baseQuality: Double,
        profile: AffinityProfile,
        penalizeEarlySkips: Boolean,
    ): Double {
        val songAffinity = profile.songScores[songId] ?: 0.0
        val artistAffinity = artistKeys
            .mapNotNull { profile.artistScores[it] }
            .takeIf { it.isNotEmpty() }
            ?.maxOrNull() ?: 0.0
        val genreAffinity = genres
            .mapNotNull { profile.genreScores[it] }
            .takeIf { it.isNotEmpty() }
            ?.average() ?: 0.0

        val raw = when (tier) {
            CandidateTier.COMFORT -> baseQuality + songAffinity * 0.65 + artistAffinity * 0.50 + genreAffinity * 0.25
            CandidateTier.DEEPENING -> baseQuality + artistAffinity * 0.70 + genreAffinity * 0.30
            CandidateTier.DISCOVERY -> baseQuality + genreAffinity * 0.55
        }

        val songCooldown = profile.songCooldownMultiplier[songId] ?: 1.0
        val artistCooldown = artistKeys
            .mapNotNull { profile.artistCooldownMultiplier[it] }
            .minOrNull() ?: 1.0

        var adjusted = raw * songCooldown * artistCooldown

        if (penalizeEarlySkips) {
            val songSkips = profile.earlySkipCountBySong[songId] ?: 0
            val artistSkips = artistKeys.maxOfOrNull { profile.earlySkipCountByArtist[it] ?: 0 } ?: 0
            if (songSkips >= 1) {
                adjusted *= when {
                    songSkips >= 3 -> 0.05
                    songSkips == 2 -> 0.18
                    else -> 0.50
                }
            }
            if (artistSkips >= 2) {
                adjusted *= if (artistSkips >= 4) 0.20 else 0.55
            }
        }

        return adjusted
    }

    internal fun exponentialDecay(ageMs: Long): Double {
        val days = ageMs.coerceAtLeast(0L).toDouble() / DAY_MS.toDouble()
        return exp(-LN2 * days / HALF_LIFE_DAYS)
    }

    internal fun songCooldownMultiplier(ageMs: Long): Double = when {
        ageMs < 0L -> 1.0
        ageMs < HOUR_MS -> 0.05
        ageMs < 6L * HOUR_MS -> 0.25
        ageMs < DAY_MS -> 0.60
        else -> 1.0
    }

    internal fun artistCooldownMultiplier(ageMs: Long): Double = when {
        ageMs < 0L -> 1.0
        ageMs < 20L * MINUTE_MS -> 0.70
        ageMs < HOUR_MS -> 0.85
        else -> 1.0
    }

    private fun resolveArtistKeys(
        ids: List<String>,
        names: List<String>,
        artistIdByKey: MutableMap<String, String>,
        artistNameByKey: MutableMap<String, String>,
    ): List<String> {
        val count = maxOf(ids.size, names.size)
        if (count == 0) return emptyList()
        val result = ArrayList<String>(count)
        for (i in 0 until count) {
            val id = ids.getOrNull(i)
            val name = names.getOrNull(i).orEmpty()
            val key = normalizeArtistKey(id, name)
            if (key.isEmpty()) continue
            if (key !in result) result += key
            if (!id.isNullOrBlank() && !id.startsWith("LA")) {
                artistIdByKey.putIfAbsent(key, id)
            }
            if (name.isNotBlank()) {
                artistNameByKey.putIfAbsent(key, name)
            }
        }
        return result
    }

    companion object {
        const val HALF_LIFE_DAYS = 14.0
        private const val MINUTE_MS = 60_000L
        private const val HOUR_MS = 60L * MINUTE_MS
        private const val DAY_MS = 24L * HOUR_MS
        private val LN2 = ln(2.0)

        private const val MANUAL_PICK_BOOST = 1.35
        private const val EARLY_SKIP_BASE_WEIGHT = -1.6
        private const val MILD_SKIP_WEIGHT = -0.2
        private const val REPEAT_SKIP_PENALTY = 0.8
        private const val GENRE_SIGNAL_FACTOR = 0.85
    }
}
