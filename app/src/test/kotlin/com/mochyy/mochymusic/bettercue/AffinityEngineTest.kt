package com.mochyy.mochymusic.bettercue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class AffinityEngineTest {
    private val engine = AffinityEngine()
    private val dayMs = 24L * 60L * 60L * 1000L
    private val hourMs = 60L * 60L * 1000L
    private val nowMs = 1_760_000_000_000L

    private fun signal(
        songId: String,
        artistId: String = "UC_artist_1",
        artistName: String = "Artist 1",
        genre: String = "indie",
        completionRatio: Float = 0.95f,
        isEarlySkip: Boolean = false,
        isManualPick: Boolean = false,
        timestamp: Long = nowMs - 2 * dayMs,
        timeBucket: TimeBucket = TimeBucket.NIGHT,
    ) = ListeningSignalEntity(
        songId = songId,
        artistIds = artistId,
        artistNames = artistName,
        genres = genre,
        completionRatio = completionRatio,
        isEarlySkip = isEarlySkip,
        isManualPick = isManualPick,
        timestamp = timestamp,
        timeBucket = timeBucket.name,
    )

    @Test
    fun `recent listens outweigh old listens due to exponential decay`() {
        val signals = listOf(
            signal(songId = "recent", artistId = "a_recent", artistName = "Recent", timestamp = nowMs - 2 * dayMs),
            signal(songId = "old", artistId = "a_old", artistName = "Old", timestamp = nowMs - 60 * dayMs),
        )
        val profile = engine.buildProfile(signals, nowMs, TimeBucket.NIGHT, penalizeEarlySkips = true)
        val recentScore = profile.artistScores.getValue("id:a_recent")
        val oldScore = profile.artistScores.getValue("id:a_old")
        assertTrue("Expected recent ($recentScore) > old ($oldScore)", recentScore > oldScore * 5.0)
    }

    @Test
    fun `time bucket mapping covers all four windows`() {
        assertEquals(TimeBucket.MORNING, TimeBucket.fromHour(8))
        assertEquals(TimeBucket.AFTERNOON, TimeBucket.fromHour(15))
        assertEquals(TimeBucket.NIGHT, TimeBucket.fromHour(21))
        assertEquals(TimeBucket.LATE_NIGHT, TimeBucket.fromHour(2))
        // Sanity check UTC timestamp conversion doesn't crash on JVM
        val bucket = TimeBucket.fromTimestamp(nowMs, ZoneOffset.UTC)
        assertTrue(bucket in TimeBucket.entries)
    }

    @Test
    fun `same time bucket gets higher affinity weight than opposite bucket`() {
        val signals = listOf(
            signal(songId = "night_song", artistId = "a_night", artistName = "Night", timeBucket = TimeBucket.NIGHT),
            signal(songId = "morning_song", artistId = "a_morning", artistName = "Morning", timeBucket = TimeBucket.MORNING),
        )
        val profile = engine.buildProfile(signals, nowMs, TimeBucket.NIGHT, penalizeEarlySkips = true)
        assertTrue(profile.artistScores.getValue("id:a_night") > profile.artistScores.getValue("id:a_morning"))
    }

    @Test
    fun `repeated early skips strongly penalize score when enabled`() {
        val signals = listOf(
            signal(songId = "s_skip", artistId = "a_skip", artistName = "Skip", completionRatio = 0.05f, isEarlySkip = true, timestamp = nowMs - 3 * dayMs),
            signal(songId = "s_skip", artistId = "a_skip", artistName = "Skip", completionRatio = 0.04f, isEarlySkip = true, timestamp = nowMs - 2 * dayMs),
            signal(songId = "s_ok", artistId = "a_ok", artistName = "Ok", completionRatio = 0.9f, isEarlySkip = false, timestamp = nowMs - 2 * dayMs),
        )
        val penalized = engine.buildProfile(signals, nowMs, TimeBucket.NIGHT, penalizeEarlySkips = true)
        val unpenalized = engine.buildProfile(signals, nowMs, TimeBucket.NIGHT, penalizeEarlySkips = false)

        val skipScoreOn = engine.scoreCandidate("s_skip", listOf("id:a_skip"), listOf("indie"), CandidateTier.COMFORT, 1.0, penalized, true)
        val skipScoreOff = engine.scoreCandidate("s_skip", listOf("id:a_skip"), listOf("indie"), CandidateTier.COMFORT, 1.0, unpenalized, false)
        assertTrue("Expected penalized ($skipScoreOn) < unpenalized ($skipScoreOff)", skipScoreOn < skipScoreOff)
        assertTrue("Expected skipped artist score negative", penalized.artistScores.getValue("id:a_skip") < 0.0)
    }

    @Test
    fun `recently played songs receive cooldown fatigue penalty`() {
        val signals = listOf(
            signal(songId = "just_played", artistId = "a1", timestamp = nowMs - 10 * 60_000L),
            signal(songId = "rested", artistId = "a2", timestamp = nowMs - 30 * hourMs),
        )
        val profile = engine.buildProfile(signals, nowMs, TimeBucket.NIGHT, penalizeEarlySkips = true)
        val justPlayed = engine.scoreCandidate("just_played", listOf("id:a1"), listOf("indie"), CandidateTier.COMFORT, 1.0, profile, true)
        val rested = engine.scoreCandidate("rested", listOf("id:a2"), listOf("indie"), CandidateTier.COMFORT, 1.0, profile, true)
        assertTrue("Expected justPlayed ($justPlayed) < rested ($rested)", justPlayed < rested)
    }
}
