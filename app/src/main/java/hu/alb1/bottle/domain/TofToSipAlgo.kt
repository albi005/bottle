package hu.alb1.bottle.domain

import hu.alb1.bottle.data.TofLogEntry

/**
 * ToF log -> sip volume algorithm matching LARQ Live (v1.11.2 `BottleVolumeAlgo`).
 *
 * Key properties verified against the reference implementation:
 * - On out-of-range readings (`distance >= tofMax`) AND sub-threshold changes ("no_change"),
 *   `lastCountedVolumeMl` is preserved and `tofSkipped = true` so small sips accumulate and
 *   can be recovered if the user refills before crossing `drinkThresholdMl`.
 * - A reading produces consumed hydration (`isValidIntake`) when
 *   `volumeAddedMl > drinkThresholdMl && !tofSkipped`. This covers both regular `Intake`
 *   events and `Fill` events that recover small-sip volume accumulated prior to refilling,
 *   while ensuring out-of-range skips never double-count previous intake.
 */
class TofAlgorithm(
    private val tofMax: Int = DEFAULT_TOF_MAX_1000ML,
    private val drinkThresholdMl: Double = DEFAULT_DRINK_THRESHOLD_ML,
    private val fillThresholdMl: Double = DEFAULT_FILL_THRESHOLD_ML,
    private val minVolumeLimitMl: Double = DEFAULT_MIN_VOLUME_LIMIT_ML,
    private val coefficients: DoubleArray = COEFF_1000ML,
) {
    init {
        require(coefficients.size == 5) { "Expected 5 polynomial coefficients, got ${coefficients.size}" }
    }

    /** Convert raw ToF distance (mm) to estimated liquid volume (ml), clamped at [minVolumeLimitMl]. */
    fun distanceToVolume(distanceMm: Int): Double {
        val d = distanceMm.toDouble()
        val d2 = d * d
        val d3 = d2 * d
        val d4 = d2 * d2
        val vol = coefficients[0] * d4 +
            coefficients[1] * d3 +
            coefficients[2] * d2 +
            coefficients[3] * d +
            coefficients[4]
        return maxOf(vol, minVolumeLimitMl)
    }

    /** Process a list of ToF logs (sorted by timestamp), returning all detected consumption events. */
    fun processLogs(logs: List<TofLogEntry>): List<Sip> {
        if (logs.isEmpty()) return emptyList()
        val sips = mutableListOf<Sip>()
        var state: BottleVolumeState? = null

        for (log in logs.sortedWith(compareBy<TofLogEntry> { it.timestamp }.thenBy { it.id })) {
            val event = processLog(log, state)
            state = event.state
            if (event.consumedMl > 0.0) {
                sips.add(Sip(timestamp = log.timestamp, volumeMl = event.consumedMl))
            }
        }
        return sips
    }

    /** Process a single ToF log entry against [previousState], returning classification and new state. */
    fun processLog(log: TofLogEntry, previousState: BottleVolumeState?): AlgoEvent {
        val d = log.distanceInMillimeter
        val calcVolume = distanceToVolume(d)

        val lastCalcVolume = previousState?.lastCalcVolumeMl ?: 0.0
        val lastCountedVolume = previousState?.lastCountedVolumeMl ?: 0.0
        val lastSkippedVolume = previousState?.lastSkippedVolumeMl ?: 0.0
        val prevVolumeAdded = previousState?.volumeAddedMl ?: 0.0
        val prevCumulative = previousState?.cumulativeCalcVolumeMl ?: 0.0
        val prevTofSkipped = previousState?.tofSkipped ?: false

        val deltaDrink = lastCountedVolume - calcVolume
        val deltaFill = calcVolume - lastCalcVolume

        val isOutOfRange = d >= tofMax
        val isFill = deltaFill > fillThresholdMl
        val isDrink = deltaDrink > drinkThresholdMl

        val eventKind: EventKind
        val volumeAdded: Double
        val newLastCounted: Double
        val newLastSkipped: Double
        val tofSkipped: Boolean

        when {
            isOutOfRange -> {
                eventKind = EventKind.SKIP_OUT_OF_RANGE
                volumeAdded = prevVolumeAdded
                newLastCounted = lastCountedVolume
                newLastSkipped = lastSkippedVolume
                tofSkipped = true
            }

            isFill -> {
                eventKind = EventKind.FILL
                volumeAdded = if (prevTofSkipped) {
                    maxOf(0.0, lastCountedVolume - lastSkippedVolume)
                } else {
                    0.0
                }
                newLastCounted = calcVolume
                newLastSkipped = lastSkippedVolume
                tofSkipped = false
            }

            isDrink -> {
                eventKind = EventKind.INTAKE
                volumeAdded = deltaDrink
                newLastCounted = calcVolume
                newLastSkipped = lastSkippedVolume
                tofSkipped = false
            }

            else -> {
                // Sub-threshold delta: keep lastCountedVolume intact so small sips accumulate.
                eventKind = EventKind.SKIP_BELOW_THRESHOLD
                volumeAdded = 0.0
                newLastCounted = lastCountedVolume
                newLastSkipped = calcVolume
                tofSkipped = true
            }
        }

        val isValidIntake = volumeAdded > drinkThresholdMl && !tofSkipped
        val consumedMl = if (isValidIntake) volumeAdded else 0.0
        val newCumulative = prevCumulative + consumedMl

        val newState = BottleVolumeState(
            lastCalcVolumeMl = calcVolume,
            lastCountedVolumeMl = newLastCounted,
            lastSkippedVolumeMl = newLastSkipped,
            volumeAddedMl = volumeAdded,
            cumulativeCalcVolumeMl = newCumulative,
            tofSkipped = tofSkipped,
            tofDistanceMm = d,
        )

        return when (eventKind) {
            EventKind.INTAKE -> AlgoEvent.Intake(consumedMl, newState)
            EventKind.FILL -> AlgoEvent.Fill(consumedMl, newState)
            EventKind.SKIP_OUT_OF_RANGE -> AlgoEvent.Skip("tof_out_of_range", newState)
            EventKind.SKIP_BELOW_THRESHOLD -> AlgoEvent.Skip("below_threshold", newState)
        }
    }

    private enum class EventKind {
        INTAKE,
        FILL,
        SKIP_OUT_OF_RANGE,
        SKIP_BELOW_THRESHOLD,
    }

    companion object {
        /** Polynomial coefficients for the 1000ml (Large) LARQ bottle. */
        val COEFF_1000ML = doubleArrayOf(
            -1.1e-6,
            5.5211e-4,
            -0.08516349,
            -0.2839113,
            1026.71212239,
        )

        /** Polynomial coefficients for the 680ml (Normal) LARQ bottle. */
        val COEFF_680ML = doubleArrayOf(
            -1.19e-6,
            5.0264e-4,
            -0.06522747,
            -0.81937241,
            715.15212206,
        )

        const val DEFAULT_TOF_MAX_1000ML = 250
        const val DEFAULT_TOF_MAX_680ML = 215
        const val DEFAULT_DRINK_THRESHOLD_ML = 15.0
        const val DEFAULT_FILL_THRESHOLD_ML = 100.0
        const val DEFAULT_MIN_VOLUME_LIMIT_ML = 0.0

        fun forBottleSize(bottleSizeMl: Int): TofAlgorithm =
            if (bottleSizeMl in 1..800) {
                TofAlgorithm(
                    tofMax = DEFAULT_TOF_MAX_680ML,
                    coefficients = COEFF_680ML,
                )
            } else {
                TofAlgorithm(
                    tofMax = DEFAULT_TOF_MAX_1000ML,
                    coefficients = COEFF_1000ML,
                )
            }
    }
}

data class BottleVolumeState(
    val lastCalcVolumeMl: Double,
    val lastCountedVolumeMl: Double,
    val lastSkippedVolumeMl: Double,
    val volumeAddedMl: Double,
    val cumulativeCalcVolumeMl: Double,
    val tofSkipped: Boolean,
    val tofDistanceMm: Int,
)

data class Sip(
    val timestamp: Long,
    val volumeMl: Double,
)

sealed class AlgoEvent {
    abstract val consumedMl: Double
    abstract val state: BottleVolumeState

    data class Intake(
        override val consumedMl: Double,
        override val state: BottleVolumeState,
    ) : AlgoEvent()

    data class Fill(
        override val consumedMl: Double,
        override val state: BottleVolumeState,
    ) : AlgoEvent()

    data class Skip(
        val reason: String,
        override val state: BottleVolumeState,
    ) : AlgoEvent() {
        override val consumedMl: Double = 0.0
    }
}
