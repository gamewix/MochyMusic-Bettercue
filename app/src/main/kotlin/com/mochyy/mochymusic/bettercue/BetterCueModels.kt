package com.mochyy.mochymusic.bettercue

import androidx.media3.common.MediaItem
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

enum class TimeBucket {
    MORNING,
    AFTERNOON,
    NIGHT,
    LATE_NIGHT;

    /** Cyclic distance bonus so listens from the same time-of-day carry higher weight. */
    fun proximityTo(other: TimeBucket): Double {
        if (this == other) return 1.45
        val rawDiff = abs(ordinal - other.ordinal)
        val cyclicDiff = minOf(rawDiff, entries.size - rawDiff)
        return if (cyclicDiff == 1) 0.95 else 0.75
    }

    companion object {
        fun fromHour(hour: Int): TimeBucket = when (hour) {
            in 6..11 -> MORNING
            in 12..18 -> AFTERNOON
            in 19..23 -> NIGHT
            else -> LATE_NIGHT
        }

        fun fromTimestamp(timestampMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): TimeBucket {
            val hour = Instant.ofEpochMilli(timestampMs).atZone(zoneId).hour
            return fromHour(hour)
        }

        fun fromStorage(raw: String?): TimeBucket =
            entries.firstOrNull { it.name == raw } ?: MORNING
    }
}

enum class CandidateTier {
    COMFORT,
    DEEPENING,
    DISCOVERY,
}

data class TierMix(
    val comfort: Float,
    val deepening: Float,
    val discovery: Float,
)

data class BetterCueSettings(
    val enabled: Boolean = true,
    val exploration: Float = DEFAULT_EXPLORATION,
    val penalizeEarlySkips: Boolean = true,
) {
    companion object {
        const val DEFAULT_EXPLORATION = 0.35f
    }
}

data class BetterCueSummary(
    val totalSignals: Int = 0,
    val earlySkipCount: Int = 0,
    val uniqueSongs: Int = 0,
    val lastSignalTimestamp: Long? = null,
    val currentBucket: TimeBucket = TimeBucket.fromTimestamp(System.currentTimeMillis()),
)

data class DiscoveryCandidate(
    val mediaItem: MediaItem,
    val songId: String,
    val artistKeys: List<String>,
    val genres: List<String>,
    val tier: CandidateTier,
    val baseQuality: Double = 1.0,
)

internal const val DELIMITER = "|"

internal fun encodeDelimited(values: List<String>): String =
    values.asSequence()
        .map { it.replace(DELIMITER, " ").trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .joinToString(DELIMITER)

internal fun decodeDelimited(raw: String): List<String> =
    if (raw.isBlank()) {
        emptyList()
    } else {
        raw.split(DELIMITER).map { it.trim() }.filter { it.isNotEmpty() }
    }

internal fun normalizeArtistKey(id: String?, name: String): String {
    val cleanId = id?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("LA") }
    if (cleanId != null) return "id:$cleanId"
    val cleanName = name.trim().lowercase(Locale.ROOT)
    return if (cleanName.isNotEmpty()) "name:$cleanName" else ""
}

internal fun normalizeGenre(raw: String?): String? {
    val clean = raw
        ?.split(",", ";", "/")
        ?.firstOrNull()
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.takeIf { it.length in 2..40 }
    return clean
}
