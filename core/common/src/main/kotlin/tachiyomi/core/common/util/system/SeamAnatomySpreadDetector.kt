package tachiyomi.core.common.util.system

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Chapter-level reading context observed so far in the active chapter.
 *
 * Portrait-only chapters (`wideFraction <= 0.25`) contain occasional double-page spreads, so any
 * wide image there is biased toward keeping whole. All-double-page chapters (`wideFraction >= 0.75`)
 * let us detect when a wide spread's crease collapses far below the chapter's normal 2-page gutter
 * width ([medianSeamWidth]), or gently confirm borderline 2-page scans without overriding clear
 * single-page spread decisions.
 */
data class ChapterSpreadPrior(
    val wideFraction: Double,
    val medianSeamWidth: Double,
)

/**
 * Opt-in seam-anatomy spread detector (`增强大跨页识别-exp1`) classifying a wide manga page as a
 * stitched 2-page scan (safe to split) vs. a continuous double-page spread (keep whole).
 *
 * Combines a center-seam pregate (`+/-2.5%` rigid column + gentle light-paper fold fallback,
 * `aspect < 2.0` obi/cover guard, and featureless flyleaf guard) with 27 multi-band geometry,
 * dual-span horizontal panel alley (including gray-toned flashback gutters), outer frame margin,
 * panel wall, and dual-strip shift-tolerant cross-seam continuity features scored by a physics
 * sign-constrained logistic model.
 */
object SeamAnatomySpreadDetector {

    const val ANALYSIS_TARGET_WIDTH = 320
    const val DEFAULT_THRESHOLD = 0.50

    data class AnalysisResult(
        val probability: Double,
        val medianSeamWidth: Double,
        val pregatePass: Boolean,
        val aspect: Double,
    )

    private const val NUM_BANDS = 8
    private const val CONTINUITY_SHIFT_MAX = 5
    private const val IDX_FRAMED_BOX_SPLIT = 16
    private const val IDX_ZERO_CONT_CUT = 17
    private const val BIAS = 4.083056427764945

    private val MEANS = doubleArrayOf(
        0.06506696428571429,
        0.07302734375,
        0.024905133928571428,
        0.0024380580357142856,
        0.0026785714285714286,
        0.0022823660714285715,
        0.01220982142857143,
        0.005357142857142857,
        0.27976190476190477,
        0.4270833333333333,
        0.4184523809523809,
        0.6264880952380952,
        0.10923255906985388,
        0.43258928571428573,
        0.3053571428571429,
        0.28214285714285714,
        0.15892857142857142,
        0.08392857142857142,
        0.23479296476848535,
        0.4418848084797811,
        0.745862439666014,
        0.14403939298532467,
        0.26568973356477915,
        0.7306959641068046,
        0.4759216058536758,
        0.09094349850241655,
        0.08055987308398631,
    )

    private val STDS = doubleArrayOf(
        0.04930285169670509,
        0.05398280070661028,
        0.01379108356582481,
        0.005935399625771966,
        0.023470427550169492,
        0.007182504971152792,
        0.02209833829330285,
        0.07299619084274891,
        0.2744170279254177,
        0.2772645307998889,
        0.3328818157965104,
        0.3189186339748305,
        0.2408542685368783,
        0.3452942470242753,
        0.46055852848825335,
        0.4500425149984415,
        0.36560946460977306,
        0.2772806634558757,
        0.2138618399711183,
        0.24922470702327096,
        0.27115275791295823,
        0.17115582811538682,
        0.22209301832381587,
        0.09726809675017556,
        0.22154394092402974,
        0.11576730919416711,
        0.09744474671785426,
    )

    private val WEIGHTS = doubleArrayOf(
        8.920452406175418e-06,
        0.10521750473924096,
        0.2876144902939955,
        0.0,
        -0.4434737212872247,
        0.0,
        0.0,
        -0.030106232539995767,
        0.0,
        0.2733994231838699,
        0.0,
        0.2716469570454693,
        -0.9776738369262544,
        0.284061679042181,
        0.0,
        0.16944727907445134,
        0.06448811395613173,
        0.12160356981412512,
        0.0,
        0.2146293255462,
        0.0,
        -0.4529828580700628,
        -0.390743131934731,
        -0.4243916497696955,
        -0.11179949796739021,
        -0.10368523644410536,
        0.17476958605402126,
    )

    /**
     * Extract all 27 seam-anatomy features and compute the split probability for an ARGB image
     * downscaled to [ANALYSIS_TARGET_WIDTH] (320 px).
     */
    fun analyze(
        pixels: IntArray,
        width: Int,
        height: Int,
        originalWidth: Int = width,
        originalHeight: Int = height,
    ): AnalysisResult {
        val aspect = if (originalHeight > 0) originalWidth.toDouble() / originalHeight.toDouble() else 0.0
        if (width <= 0 || height <= 0 || originalWidth <= 0 || originalHeight <= 0 ||
            originalWidth <= originalHeight || pixels.size < width * height || aspect >= 2.0
        ) {
            return AnalysisResult(probability = 0.0, medianSeamWidth = 0.0, pregatePass = false, aspect = aspect)
        }

        val luma = computeBt601Luma(pixels, width * height)
        val paper = estimatePaperLevel(luma)
        val y0 = max(1, (height * 0.025).toInt())
        val y1 = min(height - 1, (height * 0.975).toInt())
        if (y1 - y0 < 8) {
            return AnalysisResult(probability = 0.0, medianSeamWidth = 0.0, pregatePass = false, aspect = aspect)
        }

        val seedPlan = findCenterSeamSeeds(luma, width, y0, y1, paper)
            ?: return AnalysisResult(probability = 0.0, medianSeamWidth = 0.0, pregatePass = false, aspect = aspect)

        val groupA = measureMultiBandSeam(luma, width, y0, y1, seedPlan, paper)
        val groupB = analyzePanelAlleysAndMargins(luma, width, height, y0, y1, paper, groupA)
        val wallMetrics = measurePanelWalls(luma, width, y0, y1, paper, groupA, groupB)

        // Featureless empty flyleaf / solid endpaper guard (both sides completely blank, no walls or contrast edge).
        if (groupA.bothSidesBlank && wallMetrics.stepMin < 0.05 && wallMetrics.wallMax < 0.05) {
            return AnalysisResult(probability = 0.0, medianSeamWidth = 0.0, pregatePass = false, aspect = aspect)
        }

        val irregularVoid = if (
            groupA.medSeam >= 0.06 &&
            groupA.jitterMin >= 0.025 &&
            groupB.outerMarginFrac == 0.0 &&
            wallMetrics.wallMax < 0.05
        ) {
            1.0
        } else {
            0.0
        }
        val framedBoxSplit = if (
            groupB.outerMarginFrac >= 0.75 &&
            groupB.sideOuterBoth >= 0.5 &&
            groupA.p12Seam >= 0.020 &&
            !groupA.bothSidesBlank
        ) {
            1.0
        } else {
            0.0
        }

        val contMetrics = measureContinuity(pixels, luma, width, height, y0, y1, paper, groupA, groupB)
        val zeroContCut = if (
            wallMetrics.stepMin >= 0.85 &&
            groupA.jitterMin <= 0.008 &&
            groupA.seamCollapse <= 0.008 &&
            groupA.zeroBandsFrac == 0.0 &&
            contMetrics.bestLumaCorr <= 0.14 &&
            contMetrics.maxHalfLumaCorr <= 0.15 &&
            contMetrics.bestTexCorr <= 0.12
        ) {
            1.0
        } else {
            0.0
        }
        val halfLumaDiff = computeHalfLumaDiff(luma, width, y0, y1)

        val features = doubleArrayOf(
            groupA.p12Seam,
            groupA.medSeam,
            groupA.minSideMargin,
            groupA.seamCollapse,
            groupA.zeroBandsFrac,
            groupA.jitterMin,
            groupA.jitterMax,
            irregularVoid,
            groupB.strongMisMin,
            groupB.strongMisSum,
            groupB.softMisMin,
            groupB.softMisSum,
            groupB.maxUnbrokenSpan,
            groupB.outerMarginFrac,
            groupB.outerBoth,
            groupB.sideOuterBoth,
            framedBoxSplit,
            zeroContCut,
            wallMetrics.wallMin,
            wallMetrics.wallMax,
            wallMetrics.stepMin,
            contMetrics.bestLumaCorr,
            contMetrics.maxHalfLumaCorr,
            contMetrics.bestRgbL1Sim,
            contMetrics.bestInkIoU,
            contMetrics.bestTexCorr,
            halfLumaDiff,
        )
        return AnalysisResult(
            probability = scoreFeatures(features),
            medianSeamWidth = groupA.medSeam,
            pregatePass = true,
            aspect = aspect,
        )
    }

    fun scoreFeatures(features: DoubleArray): Double {
        require(features.size == WEIGHTS.size) { "Expected ${WEIGHTS.size} features, got ${features.size}" }
        var z = BIAS
        for (j in WEIGHTS.indices) {
            val wj = WEIGHTS[j]
            if (wj != 0.0) {
                z += wj * ((features[j] - MEANS[j]) / STDS[j])
            }
        }
        if (features[IDX_FRAMED_BOX_SPLIT] >= 0.5) {
            z = max(z, 2.0)
        }
        if (features[IDX_ZERO_CONT_CUT] >= 0.5) {
            z = max(z, 1.5)
        }
        return sigmoid(z)
    }

    fun applyChapterPrior(
        result: AnalysisResult,
        prior: ChapterSpreadPrior?,
    ): Double {
        if (!result.pregatePass) return 0.0
        if (prior == null) return result.probability

        val med = result.medianSeamWidth
        val ratio = med / max(prior.medianSeamWidth, 0.01)
        val priorDelta = when {
            prior.wideFraction <= 0.25 -> -1.5
            prior.wideFraction >= 0.75 &&
                prior.medianSeamWidth >= 0.035 &&
                ratio < 0.35 &&
                result.probability < 0.80 -> -1.2
            prior.wideFraction >= 0.75 &&
                ratio >= 0.65 &&
                med >= 0.008 &&
                result.probability >= 0.45 -> 0.4
            else -> 0.0
        }
        return sigmoid(logit(result.probability) + priorDelta)
    }

    fun isStitchedDoublePage(
        result: AnalysisResult,
        prior: ChapterSpreadPrior? = null,
        threshold: Double = DEFAULT_THRESHOLD,
    ): Boolean = applyChapterPrior(result, prior) >= threshold

    private fun computeBt601Luma(pixels: IntArray, count: Int): IntArray {
        val luma = IntArray(count)
        for (i in 0 until count) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            // Matches Pillow's BT.601 RGB -> L fixed-point conversion.
            luma[i] = (r * 19595 + g * 38470 + b * 7471 + 0x8000) ushr 16
        }
        return luma
    }

    private fun estimatePaperLevel(luma: IntArray): Int {
        val hist = IntArray(256)
        for (v in luma) hist[v.coerceIn(0, 255)]++
        var remaining = luma.size / 50
        for (lv in 255 downTo 0) {
            remaining -= hist[lv]
            if (remaining < 0) return lv
        }
        return 255
    }

    private data class ColStats(val mean: Double, val sd: Double, val vg: Double)

    private fun columnStats(luma: IntArray, width: Int, x: Int, ya: Int, yb: Int): ColStats {
        if (yb <= ya) return ColStats(128.0, 0.0, 0.0)
        val cnt = yb - ya
        var s = 0.0
        var ss = 0.0
        var vg = 0
        var prev = luma[ya * width + x]
        for (y in ya until yb) {
            val v = luma[y * width + x]
            s += v
            ss += v.toDouble() * v
            if (y > ya) vg += abs(v - prev)
            prev = v
        }
        val m = s / cnt
        val sd = sqrt(max(0.0, ss / cnt - m * m))
        return ColStats(m, sd, vg.toDouble() / max(1, cnt - 1))
    }

    private fun columnP10(luma: IntArray, width: Int, x: Int, ya: Int, yb: Int): Int {
        val cnt = yb - ya
        if (cnt <= 0) return 128
        val vals = IntArray(cnt)
        for (i in 0 until cnt) {
            vals[i] = luma[(ya + i) * width + x]
        }
        vals.sort()
        return vals[cnt / 10]
    }

    private data class SeamSeedPlan(val isLightFold: Boolean, val bandSeeds: IntArray)

    private fun findCenterSeamSeeds(
        luma: IntArray,
        width: Int,
        y0: Int,
        y1: Int,
        paper: Int,
    ): SeamSeedPlan? {
        val c0 = (width * 0.475).toInt().coerceIn(0, width - 1)
        val c1 = (width * 0.525).toInt().coerceIn(0, width - 1)
        val halfW = width / 2.0
        var bestX = -1
        var bestRoundSd = Long.MAX_VALUE
        var bestDist = Double.MAX_VALUE
        for (x in c0..c1) {
            val (m, sd, vg) = columnStats(luma, width, x, y0, y1)
            val isLight = paper >= 170 && m >= paper - 40.0
            val isDark = m <= 60.0
            if (sd <= 18.0 && vg <= 5.5 && (isLight || isDark)) {
                val rSd = round(sd * 10.0).toLong()
                val dist = abs(x - halfW)
                if (bestX < 0 || rSd < bestRoundSd || (rSd == bestRoundSd && dist < bestDist)) {
                    bestX = x
                    bestRoundSd = rSd
                    bestDist = dist
                }
            }
        }
        if (bestX >= 0) {
            return SeamSeedPlan(isLightFold = false, bandSeeds = IntArray(NUM_BANDS) { bestX })
        }

        // Gentle light-paper fold / slight horizontal tilt fallback on bright paper scans.
        if (paper >= 200) {
            val nh = max(1, y1 - y0)
            var bestStrict = -1
            var bestInkFree = -1
            var bestFoldDist = Double.MAX_VALUE
            var bestSeeds: IntArray? = null
            val shiftOrder = intArrayOf(0, -1, 1, -2, 2)
            for (x in c0..c1) {
                var strictBands = 0
                var inkFreeBands = 0
                val seeds = IntArray(NUM_BANDS) { x }
                for (k in 0 until NUM_BANDS) {
                    val ya = y0 + (nh * k) / NUM_BANDS
                    val yb = y0 + (nh * (k + 1)) / NUM_BANDS
                    var found = false
                    var bestBandStrict = false
                    var bestBandDx = Int.MAX_VALUE
                    var bestBandSd = Long.MAX_VALUE
                    var bestBandX = x
                    for (dx in shiftOrder) {
                        val xx = x + dx
                        if (xx < c0 - 2 || xx > c1 + 2 || xx !in 0 until width) continue
                        val p10 = columnP10(luma, width, xx, ya, yb)
                        val (m, sd, vg) = columnStats(luma, width, xx, ya, yb)
                        val isStrict = m >= paper - 40.0 && sd <= 14.0 && vg <= 4.5
                        val isInkFree = p10 >= paper - 105 && m >= paper - 85.0 && sd <= 30.0
                        if (isStrict || isInkFree) {
                            val absDx = abs(dx)
                            val rSd = round(sd).toLong()
                            val better = !found ||
                                (isStrict && !bestBandStrict) ||
                                (isStrict == bestBandStrict && absDx < bestBandDx) ||
                                (isStrict == bestBandStrict && absDx == bestBandDx && rSd < bestBandSd)
                            if (better) {
                                found = true
                                bestBandStrict = isStrict
                                bestBandDx = absDx
                                bestBandSd = rSd
                                bestBandX = xx
                            }
                        }
                    }
                    if (found) {
                        inkFreeBands++
                        if (bestBandStrict) strictBands++
                        seeds[k] = bestBandX
                    }
                }
                if (strictBands >= 4 && inkFreeBands >= 7) {
                    val dist = abs(x - halfW)
                    val better = bestSeeds == null ||
                        strictBands > bestStrict ||
                        (strictBands == bestStrict && inkFreeBands > bestInkFree) ||
                        (strictBands == bestStrict && inkFreeBands == bestInkFree && dist < bestFoldDist)
                    if (better) {
                        bestStrict = strictBands
                        bestInkFree = inkFreeBands
                        bestFoldDist = dist
                        bestSeeds = seeds
                    }
                }
            }
            if (bestSeeds != null) {
                return SeamSeedPlan(isLightFold = true, bandSeeds = bestSeeds)
            }
        }
        return null
    }

    private data class GroupAResult(
        val bandW: DoubleArray,
        val p12Seam: Double,
        val medSeam: Double,
        val minSideMargin: Double,
        val seamCollapse: Double,
        val zeroBandsFrac: Double,
        val jitterMin: Double,
        val jitterMax: Double,
        val bothSidesBlank: Boolean,
        val aMed: Int,
        val bMed: Int,
    )

    private fun measureMultiBandSeam(
        luma: IntArray,
        width: Int,
        y0: Int,
        y1: Int,
        seedPlan: SeamSeedPlan,
        paper: Int,
    ): GroupAResult {
        val nh = max(1, y1 - y0)
        val maxScan = (width * 0.25).toInt()
        val bandW = DoubleArray(NUM_BANDS)
        val bandA = IntArray(NUM_BANDS)
        val bandB = IntArray(NUM_BANDS)
        val bandL = DoubleArray(NUM_BANDS)
        val bandR = DoubleArray(NUM_BANDS)
        val isLightFold = seedPlan.isLightFold

        for (k in 0 until NUM_BANDS) {
            val ya = y0 + (nh * k) / NUM_BANDS
            val yb = y0 + (nh * (k + 1)) / NUM_BANDS
            val seed = seedPlan.bandSeeds[k]

            fun bandFlat(x: Int): Pair<Double, Boolean> {
                val (m, sd, vg) = columnStats(luma, width, x, ya, yb)
                if (isLightFold) {
                    val p10 = columnP10(luma, width, x, ya, yb)
                    return Pair(m, p10 >= paper - 105 && m >= paper - 85.0 && sd <= 30.0)
                }
                return Pair(m, sd <= 16.0 && vg <= 5.0)
            }

            var (sm, sflat) = bandFlat(seed)
            var seedK = seed
            if (!sflat) {
                var found = false
                for (dx in intArrayOf(-1, 1, -2, 2)) {
                    val xx = seed + dx
                    if (xx in 0 until width) {
                        val (mm, ff) = bandFlat(xx)
                        if (ff) {
                            sm = mm
                            seedK = xx
                            found = true
                            break
                        }
                    }
                }
                if (!found) {
                    bandW[k] = 0.0
                    bandA[k] = seed
                    bandB[k] = seed
                    bandL[k] = 0.0
                    bandR[k] = 0.0
                    continue
                }
            }

            var a = seedK
            var curM = sm
            var jumped = false
            val minA = max(0, seedK - maxScan)
            while (a > minA) {
                val (nm, nflat) = bandFlat(a - 1)
                if (nflat && abs(nm - curM) <= 35.0) {
                    a--
                } else if (!jumped && a >= 5 && !isLightFold) {
                    val (jm, jflat) = bandFlat(a - 2)
                    if (jflat && (jm <= 68.0 || jm >= paper - 35.0)) {
                        var ok = true
                        for (t in 1 until 4) {
                            val (tm, tflat) = bandFlat(a - 2 - t)
                            if (!(tflat && abs(tm - jm) <= 30.0)) {
                                ok = false
                                break
                            }
                        }
                        if (ok) {
                            jumped = true
                            curM = jm
                            a -= 2
                            continue
                        }
                    }
                    break
                } else {
                    break
                }
            }

            var b = seedK
            curM = sm
            jumped = false
            val maxB = min(width - 1, seedK + maxScan)
            while (b < maxB) {
                val (nm, nflat) = bandFlat(b + 1)
                if (nflat && abs(nm - curM) <= 35.0) {
                    b++
                } else if (!jumped && b <= width - 6 && !isLightFold) {
                    val (jm, jflat) = bandFlat(b + 2)
                    if (jflat && (jm <= 68.0 || jm >= paper - 35.0)) {
                        var ok = true
                        for (t in 1 until 4) {
                            val (tm, tflat) = bandFlat(b + 2 + t)
                            if (!(tflat && abs(tm - jm) <= 30.0)) {
                                ok = false
                                break
                            }
                        }
                        if (ok) {
                            jumped = true
                            curM = jm
                            b += 2
                            continue
                        }
                    }
                    break
                } else {
                    break
                }
            }

            bandW[k] = (b - a + 1).toDouble() / width
            bandA[k] = a
            bandB[k] = b
            bandL[k] = (seedK - a).toDouble() / width
            bandR[k] = (b - seedK).toDouble() / width
        }

        val bwSorted = bandW.sortedArray()
        val p12Seam = bwSorted[1]
        val medSeam = 0.5 * (bwSorted[3] + bwSorted[4])
        val blSorted = bandL.sortedArray()
        val brSorted = bandR.sortedArray()
        val minSideMargin = min(0.5 * (blSorted[3] + blSorted[4]), 0.5 * (brSorted[3] + brSorted[4]))
        // Only penalize genuine seam collapse into the narrow (< 6%) zone, not blank-page wide margins.
        val seamCollapse = max(0.0, min(medSeam, 0.06) - p12Seam)
        val zeroBandsFrac = bandW.count { it == 0.0 }.toDouble() / NUM_BANDS

        val blankL = (0 until NUM_BANDS).count { bandW[it] > 0.0 && bandL[it] >= 0.22 }
        val blankR = (0 until NUM_BANDS).count { bandW[it] > 0.0 && bandR[it] >= 0.22 }
        val bothSidesBlank = blankL >= 6 && blankR >= 6

        fun sideIqr(sideCoords: IntArray, sideWidths: DoubleArray, blankCnt: Int): Double {
            val valid = (0 until NUM_BANDS)
                .filter { bandW[it] > 0.0 && sideWidths[it] < 0.22 }
                .map { sideCoords[it] }
            if (valid.size < 3) {
                return if (!bothSidesBlank && (valid.size + blankCnt >= 5)) 0.0 else 0.15
            }
            val sv = valid.sorted()
            return (sv[(3 * sv.size) / 4] - sv[sv.size / 4]).toDouble() / width
        }

        val jitterL = sideIqr(bandA, bandL, blankL)
        val jitterR = sideIqr(bandB, bandR, blankR)
        val jitterMin = min(jitterL, jitterR)
        val jitterMax = max(jitterL, jitterR)

        val aSorted = bandA.sortedArray()
        val bSorted = bandB.sortedArray()
        val aMed = (aSorted[3] + aSorted[4]) / 2
        val bMed = (bSorted[3] + bSorted[4]) / 2

        return GroupAResult(
            bandW = bandW,
            p12Seam = p12Seam,
            medSeam = medSeam,
            minSideMargin = minSideMargin,
            seamCollapse = seamCollapse,
            zeroBandsFrac = zeroBandsFrac,
            jitterMin = jitterMin,
            jitterMax = jitterMax,
            bothSidesBlank = bothSidesBlank,
            aMed = aMed,
            bMed = bMed,
        )
    }

    private data class AlleyPassResult(
        val leftFlat: BooleanArray,
        val rightFlat: BooleanArray,
        val strongMisL: Int,
        val strongMisR: Int,
        val softMisL: Int,
        val softMisR: Int,
        val maxSpanFrac: Double,
    )

    private data class GroupBResult(
        val leftFlat: BooleanArray,
        val rightFlat: BooleanArray,
        val strongMisMin: Double,
        val strongMisSum: Double,
        val softMisMin: Double,
        val softMisSum: Double,
        val maxUnbrokenSpan: Double,
        val outerMarginFrac: Double,
        val outerBoth: Double,
        val sideOuterBoth: Double,
    )

    private fun analyzePanelAlleysAndMargins(
        luma: IntArray,
        width: Int,
        height: Int,
        y0: Int,
        y1: Int,
        paper: Int,
        groupA: GroupAResult,
    ): GroupBResult {
        val nh = max(1, y1 - y0)

        fun rowStats(xs: Int, xe: Int, allowGrayAlley: Boolean): Pair<BooleanArray, DoubleArray> {
            val mask = BooleanArray(height)
            val means = DoubleArray(height) { 128.0 }
            val n = max(1, xe - xs)
            for (y in 0 until height) {
                val off = y * width
                var s = 0.0
                var ss = 0.0
                var hg = 0
                var prev = if (xs < xe) luma[off + xs] else 0
                for (x in xs until xe) {
                    val v = luma[off + x]
                    s += v
                    ss += v.toDouble() * v
                    if (x > xs) hg += abs(v - prev)
                    prev = v
                }
                val m = s / n
                val sd = sqrt(max(0.0, ss / n - m * m))
                val hgm = hg.toDouble() / max(1, n - 1)
                means[y] = m
                val isBw = sd <= 14.0 && hgm <= 4.0 && (m >= paper - 40.0 || m <= 48.0)
                val isGray = allowGrayAlley && sd <= 10.0 && hgm <= 3.5 && m > 48.0 && m <= 135.0
                mask[y] = isBw || isGray
            }
            return Pair(mask, means)
        }

        fun borderFrac(xs: Int, xe: Int, yRow: Int, alleyMean: Double, delta: Double): Double {
            if (xe <= xs) return 0.0
            val n = xe - xs
            var best = 0.0
            for (dy in -1..1) {
                val yy = yRow + dy
                if (yy !in 0 until height) continue
                val off = yy * width
                var hit = 0
                for (x in xs until xe) {
                    if (abs(luma[off + x] - alleyMean) >= delta) hit++
                }
                best = max(best, hit.toDouble() / n)
            }
            return best
        }

        fun runAlleyPass(spanFrac: Double, pad: Int, allowGrayAlley: Boolean): AlleyPassResult {
            val spanW = max(10, (spanFrac * width).toInt())
            val xL1 = max(8, groupA.aMed - pad)
            val xL0 = max((0.04 * width).toInt(), xL1 - spanW)
            val xR0 = min(width - 9, groupA.bMed + pad)
            val xR1 = min((0.96 * width).toInt(), xR0 + spanW)
            val (lf, lm) = rowStats(xL0, xL1, allowGrayAlley)
            val (rf, rm) = rowStats(xR0, xR1, allowGrayAlley)

            fun collectAlleys(
                mask: BooleanArray,
                means: DoubleArray,
                xs: Int,
                xe: Int,
            ): Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>> {
                var top = y0
                while (top < y1 && mask[top]) top++
                var bot = y1 - 1
                while (bot > top && mask[bot]) bot--
                val softAlleys = ArrayList<Pair<Int, Int>>()
                val strongAlleys = ArrayList<Pair<Int, Int>>()
                val maxAlleyH = (0.10 * height).toInt()
                var y = top
                while (y <= bot) {
                    if (mask[y]) {
                        val ys = y
                        while (y <= bot && mask[y]) y++
                        if (y - ys <= maxAlleyH) {
                            val am = means[(ys + y - 1) / 2]
                            val topSoft = borderFrac(xs, xe, ys - 1, am, 35.0) >= 0.55
                            val botSoft = borderFrac(xs, xe, y, am, 35.0) >= 0.55
                            if (topSoft || botSoft) softAlleys.add(ys to y)
                            val topStrong = borderFrac(xs, xe, ys - 1, am, 40.0) >= 0.60
                            val botStrong = borderFrac(xs, xe, y, am, 40.0) >= 0.60
                            if (topStrong && botStrong) strongAlleys.add(ys to y)
                        }
                    } else {
                        y++
                    }
                }
                return Pair(softAlleys, strongAlleys)
            }

            val (lSoft, lStrong) = collectAlleys(lf, lm, xL0, xL1)
            val (rSoft, rStrong) = collectAlleys(rf, rm, xR0, xR1)

            fun countMismatched(alleys: List<Pair<Int, Int>>, otherFlat: BooleanArray): Int =
                alleys.count { (ys, ye) ->
                    var nonFlat = 0
                    for (y in ys until ye) {
                        if (!otherFlat[y]) nonFlat++
                    }
                    nonFlat >= max(1, (ye - ys + 1) / 2)
                }

            val strongMisL = countMismatched(lStrong, rf)
            val strongMisR = countMismatched(rStrong, lf)
            val softMisL = countMismatched(lSoft, rf)
            val softMisR = countMismatched(rSoft, lf)

            val softMaskL = BooleanArray(height)
            for ((ys, ye) in lSoft) for (y in ys until ye) softMaskL[y] = true
            val softMaskR = BooleanArray(height)
            for ((ys, ye) in rSoft) for (y in ys until ye) softMaskR[y] = true

            val straightWide = groupA.jitterMin < 0.020 && !groupA.bothSidesBlank
            var curSpan = 0
            var maxSpan = 0
            for (y in y0 until y1) {
                val k = min(NUM_BANDS - 1, ((y - y0) * NUM_BANDS) / nh)
                if (!softMaskL[y] && !softMaskR[y] && (!straightWide || groupA.bandW[k] < 0.032)) {
                    curSpan++
                    if (curSpan > maxSpan) maxSpan = curSpan
                } else {
                    curSpan = 0
                }
            }
            return AlleyPassResult(
                leftFlat = lf,
                rightFlat = rf,
                strongMisL = strongMisL,
                strongMisR = strongMisR,
                softMisL = softMisL,
                softMisR = softMisR,
                maxSpanFrac = maxSpan.toDouble() / nh,
            )
        }

        val widePass = runAlleyPass(spanFrac = 0.18, pad = 2, allowGrayAlley = false)
        val nearPass = runAlleyPass(spanFrac = 0.085, pad = 5, allowGrayAlley = true)

        val strongMisMin = min(
            1.0,
            max(min(widePass.strongMisL, widePass.strongMisR), min(nearPass.strongMisL, nearPass.strongMisR)) / 3.0,
        )
        val strongMisSum = min(
            1.0,
            max(widePass.strongMisL + widePass.strongMisR, nearPass.strongMisL + nearPass.strongMisR) / 6.0,
        )
        val softMisMin = min(
            1.0,
            max(min(widePass.softMisL, widePass.softMisR), min(nearPass.softMisL, nearPass.softMisR)) / 3.0,
        )
        val softMisSum = min(
            1.0,
            max(widePass.softMisL + widePass.softMisR, nearPass.softMisL + nearPass.softMisR) / 6.0,
        )
        val maxUnbrokenSpan = min(widePass.maxSpanFrac, nearPass.maxSpanFrac)

        val maxEdge = max(1, (0.01 * height).toInt())
        val maxNoise = max(1, (0.005 * height).toInt())

        fun measureOuter(mask: BooleanArray, fromTop: Boolean): Double {
            val lim = height / 2
            var i = 0
            fun idx(t: Int) = if (fromTop) t else (height - 1 - t)
            while (i <= maxEdge && i < lim && !mask[idx(i)]) i++
            if (i > maxEdge) return 0.0
            var bl = 0
            var no = 0
            while (i < lim) {
                if (mask[idx(i)]) {
                    bl++
                } else if (no < maxNoise && i + 1 < lim && mask[idx(i + 1)]) {
                    no++
                } else {
                    break
                }
                i++
            }
            return bl.toDouble() / height
        }

        val lTop = measureOuter(widePass.leftFlat, true)
        val lBot = measureOuter(widePass.leftFlat, false)
        val rTop = measureOuter(widePass.rightFlat, true)
        val rBot = measureOuter(widePass.rightFlat, false)

        val outerMarginFrac = listOf(lTop, lBot, rTop, rBot).count { it >= 0.02 } / 4.0
        val outerBoth = if (
            (lTop >= 0.02 || lBot >= 0.02) &&
            (rTop >= 0.02 || rBot >= 0.02) &&
            ((lTop >= 0.02 && lBot >= 0.02) || (rTop >= 0.02 && rBot >= 0.02))
        ) {
            1.0
        } else {
            0.0
        }

        fun hasSideMargin(fromLeft: Boolean): Boolean {
            var flatCols = 0
            val maxD = max(3, (width * 0.04).toInt())
            for (d in 1 until maxD) {
                val x = if (fromLeft) d else (width - 1 - d)
                val (m, sd, vg) = columnStats(luma, width, x, y0, y1)
                if (sd <= 18.0 && vg <= 5.5 && (m >= paper - 40.0 || m <= 48.0)) {
                    flatCols++
                } else if (flatCols > 0) {
                    break
                }
            }
            return flatCols >= 2
        }

        val sideOuterBoth = if (hasSideMargin(true) && hasSideMargin(false)) 1.0 else 0.0

        return GroupBResult(
            leftFlat = widePass.leftFlat,
            rightFlat = widePass.rightFlat,
            strongMisMin = strongMisMin,
            strongMisSum = strongMisSum,
            softMisMin = softMisMin,
            softMisSum = softMisSum,
            maxUnbrokenSpan = maxUnbrokenSpan,
            outerMarginFrac = outerMarginFrac,
            outerBoth = outerBoth,
            sideOuterBoth = sideOuterBoth,
        )
    }

    private data class WallResult(val wallMin: Double, val wallMax: Double, val stepMin: Double)

    private fun measurePanelWalls(
        luma: IntArray,
        width: Int,
        y0: Int,
        y1: Int,
        paper: Int,
        groupA: GroupAResult,
        groupB: GroupBResult,
    ): WallResult {
        val nh = max(1, y1 - y0)

        fun wallAndStep(xEdge: Int, direction: Int): Pair<Double, Double> {
            var bestWall = 0.0
            var bestStep = 0.0
            for (dx in -3..3) {
                val xb = xEdge + dx
                if (xb < 6 || xb >= width - 6) continue
                var active = 0
                var run = 0
                var good = 0
                var stepHit = 0
                for (y in y0 until y1) {
                    val flat = (direction == -1 && groupB.leftFlat[y]) ||
                        (direction == 1 && groupB.rightFlat[y])
                    if (flat) {
                        if (run >= 6) good += run
                        run = 0
                        continue
                    }
                    active++
                    val off = y * width
                    val mOut = 0.5 * (luma[off + xb - direction] + luma[off + xb - 2 * direction])
                    val vB = min(luma[off + xb], luma[off + xb + direction]).toDouble()
                    val vInMean = (
                        luma[off + xb + 3 * direction] +
                            luma[off + xb + 4 * direction] +
                            luma[off + xb + 5 * direction]
                        ) / 3.0
                    if (abs(mOut - vB) >= 50.0) stepHit++
                    val isLightWall = mOut >= paper - 40.0 && vB <= paper - 65.0 && (vInMean - vB) >= 25.0
                    val isDarkWall = mOut <= 48.0 && luma[off + xb] >= 90
                    if (isLightWall || isDarkWall) {
                        run++
                    } else {
                        if (run >= 6) good += run
                        run = 0
                    }
                }
                if (run >= 6) good += run
                if (active >= nh * 0.2) {
                    bestWall = max(bestWall, good.toDouble() / active)
                    bestStep = max(bestStep, stepHit.toDouble() / active)
                }
            }
            return Pair(bestWall, bestStep)
        }

        val (wallL, stepL) = wallAndStep(groupA.aMed, -1)
        val (wallR, stepR) = wallAndStep(groupA.bMed, 1)
        return WallResult(
            wallMin = min(wallL, wallR),
            wallMax = max(wallL, wallR),
            stepMin = min(stepL, stepR),
        )
    }

    private data class StripProfiles(
        val l: DoubleArray,
        val r: DoubleArray,
        val g: DoubleArray,
        val b: DoubleArray,
        val ink: IntArray,
        val tex: DoubleArray,
    )

    private data class ContResult(
        val bestLumaCorr: Double,
        val maxHalfLumaCorr: Double,
        val bestRgbL1Sim: Double,
        val bestInkIoU: Double,
        val bestTexCorr: Double,
    )

    private fun measureContinuity(
        pixels: IntArray,
        luma: IntArray,
        width: Int,
        height: Int,
        y0: Int,
        y1: Int,
        paper: Int,
        groupA: GroupAResult,
        groupB: GroupBResult,
    ): ContResult {
        val inkTh = max(1, paper - 60)

        fun stripProfs(xs: Int, xe: Int): StripProfiles {
            val cnt = max(1, xe - xs)
            val pl = DoubleArray(height)
            val pr = DoubleArray(height)
            val pg = DoubleArray(height)
            val pb = DoubleArray(height)
            val pink = IntArray(height)
            val ptex = DoubleArray(height)
            for (y in 0 until height) {
                val off = y * width
                var sl = 0
                var sr = 0
                var sg = 0
                var sb = 0
                var ic = 0
                var tv = 0
                var prev = if (xs < xe) luma[off + xs] else 0
                for (x in xs until xe) {
                    val idx = off + x
                    val lv = luma[idx]
                    val c = pixels[idx]
                    sl += lv
                    sr += (c ushr 16) and 0xFF
                    sg += (c ushr 8) and 0xFF
                    sb += c and 0xFF
                    if (lv < inkTh) ic++
                    if (x > xs) tv += abs(lv - prev)
                    prev = lv
                }
                pl[y] = sl.toDouble() / cnt
                pr[y] = sr.toDouble() / cnt
                pg[y] = sg.toDouble() / cnt
                pb[y] = sb.toDouble() / cnt
                pink[y] = if (ic >= max(1, cnt / 4)) 1 else 0
                ptex[y] = tv.toDouble() / max(1, cnt - 1)
            }
            return StripProfiles(pl, pr, pg, pb, pink, ptex)
        }

        fun corrPair(
            pL: StripProfiles,
            pR: StripProfiles,
            ys: Int,
            ye: Int,
            shift: Int,
        ): DoubleArray {
            var n = 0
            var sL = 0.0
            var sR = 0.0
            var sLL = 0.0
            var sRR = 0.0
            var sLR = 0.0
            var l1Sum = 0.0
            var inter = 0
            var union = 0
            var tL = 0.0
            var tR = 0.0
            var tLL = 0.0
            var tRR = 0.0
            var tLR = 0.0
            for (y in ys until ye) {
                val yr = y + shift
                if (yr < ys || yr >= ye) continue
                if (groupB.leftFlat[y] && groupB.rightFlat[yr]) continue
                n++
                val a = pL.l[y]
                val b = pR.l[yr]
                sL += a
                sR += b
                sLL += a * a
                sRR += b * b
                sLR += a * b
                l1Sum += (abs(pL.r[y] - pR.r[yr]) + abs(pL.g[y] - pR.g[yr]) + abs(pL.b[y] - pR.b[yr])) / 765.0
                val iL = pL.ink[y]
                val iR = pR.ink[yr]
                if (iL != 0 && iR != 0) inter++
                if (iL != 0 || iR != 0) union++
                val ta = pL.tex[y]
                val tb = pR.tex[yr]
                tL += ta
                tR += tb
                tLL += ta * ta
                tRR += tb * tb
                tLR += ta * tb
            }
            if (n < 12) return doubleArrayOf(0.0, 0.0, 0.0, 0.0)
            val mL = sL / n
            val mR = sR / n
            val vL = sLL / n - mL * mL
            val vR = sRR / n - mR * mR
            val lcorr = if (vL > 1e-6 && vR > 1e-6) {
                max(0.0, (sLR / n - mL * mR) / sqrt(vL * vR))
            } else {
                0.0
            }
            val rgbSim = max(0.0, 1.0 - l1Sum / n)
            val iou = if (union > 0) inter.toDouble() / union else 0.0
            val mtL = tL / n
            val mtR = tR / n
            val vtL = tLL / n - mtL * mtL
            val vtR = tRR / n - mtR * mtR
            val tcorr = if (vtL > 1e-6 && vtR > 1e-6) {
                max(0.0, (tLR / n - mtL * mtR) / sqrt(vtL * vtR))
            } else {
                0.0
            }
            return doubleArrayOf(lcorr, rgbSim, iou, tcorr)
        }

        fun computeCont(gap: Int, stripW: Int): ContResult {
            val lx1 = max(2, groupA.aMed - gap)
            val lx0 = max(0, lx1 - stripW)
            val rx0 = min(width - 2, groupA.bMed + gap)
            val rx1 = min(width, rx0 + stripW)
            val pL = stripProfs(lx0, lx1)
            val pR = stripProfs(rx0, rx1)
            val ym = (y0 + y1) / 2
            var bestLumaCorr = 0.0
            var maxHalfLumaCorr = 0.0
            var bestRgbL1Sim = 0.0
            var bestInkIoU = 0.0
            var bestTexCorr = 0.0
            for (sh in -CONTINUITY_SHIFT_MAX..CONTINUITY_SHIFT_MAX) {
                val full = corrPair(pL, pR, y0, y1, sh)
                if (full[0] > bestLumaCorr) bestLumaCorr = full[0]
                if (full[1] > bestRgbL1Sim) bestRgbL1Sim = full[1]
                if (full[2] > bestInkIoU) bestInkIoU = full[2]
                if (full[3] > bestTexCorr) bestTexCorr = full[3]
                val top = corrPair(pL, pR, y0, ym, sh)
                val bot = corrPair(pL, pR, ym, y1, sh)
                if (top[0] > maxHalfLumaCorr) maxHalfLumaCorr = top[0]
                if (bot[0] > maxHalfLumaCorr) maxHalfLumaCorr = bot[0]
            }
            return ContResult(bestLumaCorr, maxHalfLumaCorr, bestRgbL1Sim, bestInkIoU, bestTexCorr)
        }

        val near = computeCont(gap = 2, stripW = 8)
        val interior = computeCont(gap = 5, stripW = 10)
        val bestLuma = if (near.bestLumaCorr > 0.0 && interior.bestLumaCorr > 0.0) {
            min(near.bestLumaCorr, interior.bestLumaCorr)
        } else {
            max(near.bestLumaCorr, interior.bestLumaCorr)
        }
        return ContResult(
            bestLumaCorr = bestLuma,
            maxHalfLumaCorr = min(near.maxHalfLumaCorr, interior.maxHalfLumaCorr),
            bestRgbL1Sim = min(near.bestRgbL1Sim, interior.bestRgbL1Sim),
            bestInkIoU = min(near.bestInkIoU, interior.bestInkIoU),
            bestTexCorr = min(near.bestTexCorr, interior.bestTexCorr),
        )
    }

    private fun computeHalfLumaDiff(luma: IntArray, width: Int, y0: Int, y1: Int): Double {
        val lx0 = (width * 0.08).toInt()
        val lx1 = (width * 0.46).toInt()
        val rx0 = (width * 0.54).toInt()
        val rx1 = (width * 0.92).toInt()
        var leftSum = 0L
        var rightSum = 0L
        var leftCnt = 0
        var rightCnt = 0
        var y = y0
        while (y < y1) {
            val off = y * width
            var x = lx0
            while (x < lx1) {
                leftSum += luma[off + x]
                leftCnt++
                x += 2
            }
            x = rx0
            while (x < rx1) {
                rightSum += luma[off + x]
                rightCnt++
                x += 2
            }
            y += 2
        }
        val leftMean = leftSum.toDouble() / max(1, leftCnt)
        val rightMean = rightSum.toDouble() / max(1, rightCnt)
        return abs(leftMean - rightMean) / 255.0
    }

    private fun sigmoid(z: Double): Double = when {
        z >= 0.0 -> 1.0 / (1.0 + exp(-z))
        else -> {
            val ez = exp(z)
            ez / (1.0 + ez)
        }
    }

    private fun logit(p: Double): Double {
        val clamped = p.coerceIn(1e-6, 1.0 - 1e-6)
        return ln(clamped / (1.0 - clamped))
    }
}
