package tachiyomi.core.common.util.system

/**
 * Thread-safe per-chapter observation accumulator for online spread calibration.
 *
 * Records whether each observed page in a chapter is wide (`w > h`) and, for wide pages with a
 * physical center seam, its median gutter width fraction. Once enough pages in the chapter are
 * observed, [currentPrior] supplies [ChapterSpreadPrior] so single portrait-heavy chapters protect
 * rare double spreads and double-page chapters catch collapsed-seam spreads vs. consistent splits.
 */
class ChapterSpreadCalibrator {

    private data class Observation(
        val isWide: Boolean,
        val medianSeamWidth: Double?,
    )

    private val observations = HashMap<Int, Observation>()

    @Synchronized
    fun hasObservation(pageIndex: Int): Boolean = observations.containsKey(pageIndex)

    @Synchronized
    fun observedCount(): Int = observations.size

    @Synchronized
    fun record(
        pageIndex: Int,
        isWide: Boolean,
        medianSeamWidth: Double? = null,
    ) {
        observations[pageIndex] = Observation(isWide = isWide, medianSeamWidth = medianSeamWidth)
    }

    @Synchronized
    fun currentPrior(): ChapterSpreadPrior? {
        if (observations.size < MIN_CHAPTER_OBS) return null

        val wideCount = observations.values.count { it.isWide }
        val wideFrac = wideCount.toDouble() / observations.size
        if (wideFrac <= 0.25) {
            return ChapterSpreadPrior(wideFraction = wideFrac, medianSeamWidth = 0.0)
        }
        if (wideFrac >= 0.75) {
            val seams = observations.values
                .mapNotNull { it.medianSeamWidth }
                .filter { it > 0.0 }
                .sorted()
            if (seams.size < MIN_SEAM_OBS) return null
            val mid = seams.size / 2
            val median = if (seams.size % 2 == 1) {
                seams[mid]
            } else {
                0.5 * (seams[mid - 1] + seams[mid])
            }
            return ChapterSpreadPrior(wideFraction = wideFrac, medianSeamWidth = median)
        }
        return ChapterSpreadPrior(wideFraction = wideFrac, medianSeamWidth = 0.0)
    }

    @Synchronized
    fun clear() {
        observations.clear()
    }

    companion object {
        private const val MIN_CHAPTER_OBS = 4
        private const val MIN_SEAM_OBS = 3
    }
}
