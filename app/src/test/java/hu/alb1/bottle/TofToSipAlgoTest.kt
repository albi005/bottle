package hu.alb1.bottle

import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.domain.AlgoEvent
import hu.alb1.bottle.domain.BottleVolumeState
import hu.alb1.bottle.domain.TofAlgorithm
import hu.alb1.bottle.proto.CapEnumTofTriggerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TofToSipAlgoTest {

    private val algo = TofAlgorithm()

    @Test
    fun `distance 0 gives nominal full 1000ml bottle volume`() {
        assertEquals(1026.71, algo.distanceToVolume(0), 0.1)
    }

    @Test
    fun `680ml bottle factory selects 680ml coefficients`() {
        val normalAlgo = TofAlgorithm.forBottleSize(680)
        assertEquals(715.15, normalAlgo.distanceToVolume(0), 0.1)
    }

    @Test
    fun `volume decreases monotonically with distance across valid range`() {
        var prev = algo.distanceToVolume(0)
        for (d in 10..200 step 10) {
            val curr = algo.distanceToVolume(d)
            assertTrue("at d=$d: $curr >= $prev", curr < prev)
            prev = curr
        }
    }

    @Test
    fun `out-of-range distance clamps at minVolumeLimit`() {
        assertEquals(0.0, algo.distanceToVolume(999), 0.001)
    }

    @Test
    fun `single drink from full bottle produces one intake event`() {
        val entries = listOf(
            tofLog(0, 100),
            tofLog(55, 200),
        )
        val sips = algo.processLogs(entries)
        assertEquals(1, sips.size)
        assertEquals(200L, sips[0].timestamp)
        assertEquals(algo.distanceToVolume(0) - algo.distanceToVolume(55), sips[0].volumeMl, 0.01)
    }

    @Test
    fun `small gradual sips accumulate until crossing drink threshold`() {
        // Each 1mm step around 40mm drops ~4-5ml (< 15ml threshold), so individual steps
        // are skipped while preserving lastCountedVolume until the cumulative drop exceeds 15ml.
        val entries = listOf(
            tofLog(40, 100), // baseline
            tofLog(41, 110), // ~4.5ml drop -> skip
            tofLog(42, 120), // ~9.1ml total -> skip
            tofLog(43, 130), // ~13.7ml total -> skip
            tofLog(44, 140), // ~18.4ml total (> 15ml) -> INTAKE!
        )
        val sips = algo.processLogs(entries)
        assertEquals(1, sips.size)
        assertEquals(140L, sips[0].timestamp)
        assertEquals(algo.distanceToVolume(40) - algo.distanceToVolume(44), sips[0].volumeMl, 0.01)
    }

    @Test
    fun `fill after small skipped sip recovers accumulated volume if above threshold`() {
        val algoCustom = TofAlgorithm(drinkThresholdMl = 10.0)
        val entries = listOf(
            tofLog(40, 100),
            tofLog(41, 110), // tiny drop -> skip (sets lastSkippedVolume, tofSkipped = true)
            tofLog(0, 120),  // refill (FILL)
        )
        val events = runEvents(algoCustom, entries)
        assertTrue(events[1] is AlgoEvent.Skip)
        assertTrue(events[2] is AlgoEvent.Fill)
    }

    @Test
    fun `consecutive tof out-of-range skips do NOT double-count previous intake in cumulative`() {
        val entries = listOf(
            tofLog(0, 100),   // full
            tofLog(80, 200),  // drink ~317ml
            tofLog(999, 300), // out-of-range skip
            tofLog(999, 400), // out-of-range skip
            tofLog(999, 500), // out-of-range skip
        )

        val events = runEvents(algo, entries)
        val expectedSip = algo.distanceToVolume(0) - algo.distanceToVolume(80)

        assertEquals(expectedSip, events[1].consumedMl, 0.01)
        assertEquals(0.0, events[2].consumedMl, 0.001)
        assertEquals(0.0, events[3].consumedMl, 0.001)
        assertEquals(0.0, events[4].consumedMl, 0.001)
        assertEquals(expectedSip, events.last().state.cumulativeCalcVolumeMl, 0.01)

        val sips = algo.processLogs(entries)
        assertEquals(1, sips.size)
        assertEquals(expectedSip, sips[0].volumeMl, 0.01)
    }

    @Test
    fun `fill followed by drink reports only the drinks`() {
        val entries = listOf(
            tofLog(0, 100),
            tofLog(100, 200), // drink
            tofLog(0, 300),   // fill
            tofLog(50, 400),  // drink
        )
        val sips = algo.processLogs(entries)
        assertEquals(2, sips.size)
        assertEquals(200L, sips[0].timestamp)
        assertEquals(400L, sips[1].timestamp)
    }

    @Test
    fun `empty and single entries return no sips`() {
        assertTrue(algo.processLogs(emptyList()).isEmpty())
        assertTrue(algo.processLogs(listOf(tofLog(50, 100))).isEmpty())
    }

    @Test
    fun `cumulative volume equals sum of emitted sips`() {
        val entries = listOf(
            tofLog(0, 100),
            tofLog(40, 200),
            tofLog(80, 300),
            tofLog(120, 400),
            tofLog(0, 500),
            tofLog(60, 600),
        )
        val events = runEvents(algo, entries)
        val sips = algo.processLogs(entries)
        assertEquals(
            sips.sumOf { it.volumeMl },
            events.last().state.cumulativeCalcVolumeMl,
            0.01,
        )
    }

    private fun runEvents(algorithm: TofAlgorithm, entries: List<TofLogEntry>): List<AlgoEvent> {
        var state: BottleVolumeState? = null
        return entries.map { log ->
            val event = algorithm.processLog(log, state)
            state = event.state
            event
        }
    }

    private fun tofLog(
        distanceMm: Int,
        timestamp: Long,
        triggerType: CapEnumTofTriggerType = CapEnumTofTriggerType.TYPE_REQUEST,
    ) = TofLogEntry(
        bottleName = "LARQ_0jMdSZS8blV",
        timestamp = timestamp,
        triggerType = triggerType,
        distanceInMillimeter = distanceMm,
        kcps = 100,
        uvLedTempInOhm = 0f,
    )
}
