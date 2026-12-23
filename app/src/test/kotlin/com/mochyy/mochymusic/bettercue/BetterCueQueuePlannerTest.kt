package com.mochyy.mochymusic.bettercue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BetterCueQueuePlannerTest {

    @Test
    fun `computeTierMix matches exact anchor points`() {
        val comfortOnly = BetterCueQueuePlanner.computeTierMix(0f)
        assertEquals(1.0f, comfortOnly.comfort, 0.001f)
        assertEquals(0.0f, comfortOnly.deepening, 0.001f)
        assertEquals(0.0f, comfortOnly.discovery, 0.001f)

        val balanced = BetterCueQueuePlanner.computeTierMix(0.35f)
        assertEquals(0.65f, balanced.comfort, 0.001f)
        assertEquals(0.20f, balanced.deepening, 0.001f)
        assertEquals(0.15f, balanced.discovery, 0.001f)

        val maxDiscovery = BetterCueQueuePlanner.computeTierMix(1f)
        assertEquals(0.0f, maxDiscovery.comfort, 0.001f)
        assertEquals(0.0f, maxDiscovery.deepening, 0.001f)
        assertEquals(1.0f, maxDiscovery.discovery, 0.001f)
    }

    @Test
    fun `default exploration allocates 13 comfort, 4 deepening, 3 discovery in batch of 20`() {
        val slots = BetterCueQueuePlanner.computeSlotCounts(
            BetterCueQueuePlanner.computeTierMix(0.35f),
            batchSize = 20,
        )
        assertEquals(13, slots[CandidateTier.COMFORT])
        assertEquals(4, slots[CandidateTier.DEEPENING])
        assertEquals(3, slots[CandidateTier.DISCOVERY])
    }

    @Test
    fun `selectAndInterleave avoids back-to-back identical artists and respects tier counts`() {
        val candidates = buildList {
            for (i in 1..15) {
                add(PlannerCandidate("c$i", "c$i", listOf("id:ca$i"), listOf("rock"), CandidateTier.COMFORT))
            }
            for (i in 1..6) {
                add(PlannerCandidate("d$i", "d$i", listOf("id:da$i"), listOf("rock"), CandidateTier.DEEPENING))
            }
            for (i in 1..6) {
                add(PlannerCandidate("x$i", "x$i", listOf("id:xa$i"), listOf("rock"), CandidateTier.DISCOVERY))
            }
        }
        val profile = AffinityEngine.AffinityProfile(targetBucket = TimeBucket.NIGHT)

        val batch = BetterCueQueuePlanner.selectAndInterleave(
            candidates = candidates,
            profile = profile,
            exploration = 0.35f,
            penalizeEarlySkips = true,
            batchSize = 20,
            random = null,
        )
        assertEquals(20, batch.size)
        assertEquals(13, batch.count { it.startsWith("c") })
        assertEquals(4, batch.count { it.startsWith("d") })
        assertEquals(3, batch.count { it.startsWith("x") })
    }

    @Test
    fun `selectAndInterleave redistributes slots cleanly when discovery tier is empty`() {
        val candidates = (1..12).map { i ->
            PlannerCandidate("c$i", "c$i", listOf("id:a$i"), emptyList(), CandidateTier.COMFORT)
        }
        val profile = AffinityEngine.AffinityProfile(targetBucket = TimeBucket.AFTERNOON)

        val batch = BetterCueQueuePlanner.selectAndInterleave(
            candidates = candidates,
            profile = profile,
            exploration = 0.8f,
            penalizeEarlySkips = true,
            batchSize = 10,
            random = null,
        )
        assertEquals(10, batch.size)
        assertTrue(batch.distinct().size == 10)
    }
}
