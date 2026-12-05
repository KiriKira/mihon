package eu.kanade.tachiyomi.ui.reader.viewer

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.SeamAnatomySpreadDetector

/**
 * Coordinates per-chapter page aspect and seam observations for "skip splitting double-page
 * spreads" without triggering network loads for unloaded pages.
 */
internal object SpreadSplitHelper {

    private const val WARMUP_TARGET_OBSERVATIONS = 6
    private const val MAX_WARMUP_STRIDE_SAMPLES = 8
    private const val MAX_WARMUP_WIDE_ANALYSES = 6

    fun recordPortraitPage(page: ReaderPage) {
        page.chapter.spreadCalibrator.record(page.index, isWide = false)
    }

    fun isStitchedWidePage(page: ReaderPage, imageSource: BufferedSource): Boolean {
        val analysis = ImageUtil.analyzeWidePageSpread(imageSource) ?: return true
        val calibrator = page.chapter.spreadCalibrator
        calibrator.record(
            pageIndex = page.index,
            isWide = true,
            medianSeamWidth = analysis.medianSeamWidth.takeIf { analysis.pregatePass && it > 0.0 },
        )
        warmupCalibratorIfNeeded(page)
        return SeamAnatomySpreadDetector.isStitchedDoublePage(analysis, calibrator.currentPrior())
    }

    private fun warmupCalibratorIfNeeded(currentPage: ReaderPage) {
        val calibrator = currentPage.chapter.spreadCalibrator
        if (calibrator.observedCount() >= WARMUP_TARGET_OBSERVATIONS) return

        val readyCandidates = currentPage.chapter.pages.orEmpty().filter { other ->
            other.index != currentPage.index &&
                other.status == Page.State.Ready &&
                other.stream != null &&
                !calibrator.hasObservation(other.index)
        }
        if (readyCandidates.isEmpty()) return

        val step = (readyCandidates.size.toDouble() / MAX_WARMUP_STRIDE_SAMPLES).coerceAtLeast(1.0)
        var wideAnalyzed = 0
        var i = 0
        while (i < MAX_WARMUP_STRIDE_SAMPLES && i * step < readyCandidates.size) {
            val candidate = readyCandidates[(i * step).toInt()]
            i++
            if (calibrator.hasObservation(candidate.index)) continue
            val streamProvider = candidate.stream ?: continue
            try {
                val peekBuffer = streamProvider().use { input ->
                    Buffer().apply { readFrom(input) }
                }
                if (!ImageUtil.isWideImage(peekBuffer)) {
                    calibrator.record(candidate.index, isWide = false)
                } else if (wideAnalyzed < MAX_WARMUP_WIDE_ANALYSES) {
                    wideAnalyzed++
                    val candidateAnalysis = ImageUtil.analyzeWidePageSpread(peekBuffer) ?: continue
                    calibrator.record(
                        pageIndex = candidate.index,
                        isWide = true,
                        medianSeamWidth = candidateAnalysis.medianSeamWidth.takeIf {
                            candidateAnalysis.pregatePass && it > 0.0
                        },
                    )
                }
            } catch (_: Exception) {
                // Skip unreadable or stale streams during opportunistic warmup.
            }
        }
    }
}
