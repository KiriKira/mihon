package tachiyomi.core.common.util.system

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import kotlin.math.abs
import kotlin.math.max

class SeamAnatomySpreadDetectorTest {

    private val width = 320
    private val height = 224

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun gray(v: Int): Int = argb(v, v, v)

    /** Continuous rich scene pattern across the canvas so halves genuinely correlate across center. */
    private fun artColor(x: Int, y: Int): Int {
        val band = ((y * 3 + x / 6) % 185) + 45
        val horizon = if ((y + x / 10).mod(28) < 5) 35 else band
        return gray(horizon.coerceIn(25, 235))
    }

    private fun buildImage(
        w: Int = width,
        h: Int = height,
        pixelAt: (x: Int, y: Int) -> Int,
    ): IntArray = IntArray(w * h) { idx -> pixelAt(idx % w, idx / w) }

    @Test
    fun `seamless continuous spread fails pregate and stays whole`() {
        val pixels = buildImage { x, y -> artColor(x, y) }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertFalse(res.pregatePass)
        assertFalse(SeamAnatomySpreadDetector.isStitchedDoublePage(res))
    }

    @Test
    fun `thin white crease over continuous spread is kept whole`() {
        val cx = width / 2
        val pixels = buildImage { x, y ->
            if (x in cx - 1..cx) gray(255) else artColor(x, y)
        }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertTrue(res.pregatePass)
        assertFalse(SeamAnatomySpreadDetector.isStitchedDoublePage(res), "Expected keep whole, prob=${res.probability}")
    }

    @Test
    fun `vertically shifted creased spread is still kept whole`() {
        val cx = width / 2
        val shift = 6
        val pixels = buildImage { x, y ->
            when {
                x in cx - 1..cx + 1 -> gray(252)
                x < cx && y >= height - shift -> gray(255)
                x >= cx && y < shift -> gray(255)
                x >= cx -> artColor(x, y - shift)
                else -> artColor(x, y)
            }
        }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertTrue(res.pregatePass)
        assertFalse(SeamAnatomySpreadDetector.isStitchedDoublePage(res), "Expected keep whole, prob=${res.probability}")
    }

    @Test
    fun `dark red illustration without bright paper fails light pregate and stays whole`() {
        val cx = width / 2
        val pixels = buildImage { x, y ->
            if (x == cx) argb(190, 45, 45) else argb(175 + ((x * 7 + y * 5) % 45), 35 + ((x + y) % 30), 35)
        }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertFalse(res.pregatePass)
        assertFalse(SeamAnatomySpreadDetector.isStitchedDoublePage(res))
    }

    @Test
    fun `ultra wide cover or obi triggers aspect guard`() {
        val w = 320
        val h = 100
        val pixels = buildImage(w, h) { x, y -> if (x in 156..164) gray(255) else artColor(x, y) }
        val res = SeamAnatomySpreadDetector.analyze(pixels, w, h, originalWidth = 960, originalHeight = 300)
        assertFalse(res.pregatePass)
        assertEquals(3.2, res.aspect, 1e-6)
        assertFalse(SeamAnatomySpreadDetector.isStitchedDoublePage(res))
    }

    @Test
    fun `empty dark flyleaf without walls is kept whole`() {
        val pixels = buildImage { x, y ->
            if (x in 70..75 && y in 90..120) gray(210) else gray(30)
        }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertFalse(res.pregatePass)
        assertFalse(SeamAnatomySpreadDetector.isStitchedDoublePage(res))
    }

    @Test
    fun `wide blank left page next to framed right page is split`() {
        val cx = width / 2
        val pixels = buildImage { x, y ->
            val inRightPageArt = x in (cx + 28)..(width - 14) && y in 16..(height - 17)
            val isRightAlley = y in 108..116
            when {
                inRightPageArt && !isRightAlley -> gray(75 + (x * 11 + y * 7) % 100)
                else -> gray(254)
            }
        }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertTrue(res.pregatePass)
        assertTrue(
            SeamAnatomySpreadDetector.isStitchedDoublePage(res),
            "Expected wide-margin split, prob=${res.probability}",
        )
    }

    @Test
    fun `framed two page scan with outer margins and panel walls is split`() {
        val cx = width / 2
        val pixels = buildImage { x, y ->
            val inCenterGutter = x in cx - 3..cx + 2
            val inOuter = y < 12 || y >= height - 12 || x < 14 || x >= width - 14
            val isLeft = x < cx
            val isAlley = if (isLeft) {
                y in 70..78 || y in 144..152
            } else {
                y in 108..118
            }
            val isWall = (isLeft && x == cx - 4) || (!isLeft && x == cx + 3) ||
                (
                    !inOuter && !inCenterGutter && !isAlley && (
                        (isLeft && (y == 12 || y == 69 || y == 79 || y == 143 || y == 153 || y == height - 13)) ||
                            (!isLeft && (y == 12 || y == 107 || y == 119 || y == height - 13))
                        )
                    )
            when {
                inCenterGutter || inOuter || isAlley -> gray(254)
                isWall -> gray(20)
                isLeft -> gray(120 + (x * 7 + y * 13) % 90)
                else -> gray(70 + (x * 11 + y * 5) % 100)
            }
        }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertTrue(res.pregatePass)
        assertTrue(SeamAnatomySpreadDetector.isStitchedDoublePage(res), "Expected split, prob=${res.probability}")
    }

    @Test
    fun `tight crop two page scan with panel walls and uncorrelated art is split`() {
        val cx = width / 2
        val pixels = buildImage { x, y ->
            val inGutter = x in cx - 2..cx + 2
            val isLeft = x < cx
            val inOuter = (!isLeft && (y < 8 || y >= height - 8)) || (isLeft && y < 8)
            val isAlley = if (isLeft) y in 62..69 || y in 140..147 else y in 95..103 || y in 168..175
            val isWall = !inGutter && !inOuter && !isAlley && (
                (isLeft && x in cx - 4..cx - 3) || (!isLeft && x in cx + 3..cx + 4) ||
                    (isLeft && (y == 8 || y == 61 || y == 70 || y == 139 || y == 148)) ||
                    (!isLeft && (y == 8 || y == 94 || y == 104 || y == 167 || y == 176 || y == height - 9))
                )
            when {
                inGutter || inOuter || isAlley -> gray(252)
                isWall -> gray(18)
                isLeft -> gray(95 + (x * 17 + y * 23) % 90)
                else -> gray(65 + (x * 29 + y * 7) % 110)
            }
        }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertTrue(res.pregatePass)
        assertTrue(SeamAnatomySpreadDetector.isStitchedDoublePage(res), "Expected tight split, prob=${res.probability}")
    }

    @Test
    fun `asymmetric black margin page next to white manga page is split`() {
        val cx = width / 2
        val pixels = buildImage { x, y ->
            val inCenterDarkBand = x in cx - 6..cx
            val isLeft = x < cx - 6
            when {
                inCenterDarkBand -> gray(12)
                isLeft -> {
                    if (y in 20..height - 21 && x in 18..cx - 10) gray(190 + (x + y) % 50) else gray(10)
                }
                else -> {
                    val inOuter = y < 14 || y >= height - 14 || x >= width - 12 || x <= cx + 8
                    val isAlley = y in 105..114
                    if (inOuter || isAlley) gray(254) else gray(80 + (x * 3 + y * 9) % 100)
                }
            }
        }
        val res = SeamAnatomySpreadDetector.analyze(pixels, width, height)
        assertTrue(res.pregatePass)
        assertTrue(SeamAnatomySpreadDetector.isStitchedDoublePage(res), "Expected B/W split, prob=${res.probability}")
    }

    @Test
    fun `chapter calibrator protects portrait chapters and avoids flipping confident keeps`() {
        val cal = ChapterSpreadCalibrator()
        cal.record(0, isWide = false)
        cal.record(1, isWide = false)
        cal.record(2, isWide = true, medianSeamWidth = 0.015)
        assertNull(cal.currentPrior(), "Need >= 4 observations")

        cal.record(2, isWide = true, medianSeamWidth = 0.014)
        assertEquals(3, cal.observedCount())
        assertNull(cal.currentPrior())

        cal.record(3, isWide = false)
        val portraitPrior = cal.currentPrior()
        assertNotNull(portraitPrior)
        assertEquals(0.25, portraitPrior!!.wideFraction, 1e-6)

        val borderRes = SeamAnatomySpreadDetector.AnalysisResult(0.60, 0.015, true, 1.35)
        assertTrue(SeamAnatomySpreadDetector.applyChapterPrior(borderRes, portraitPrior) < 0.30)

        cal.clear()
        assertEquals(0, cal.observedCount())

        // Double-page chapter with ~0.061 normal gutter
        cal.record(0, isWide = true, medianSeamWidth = 0.055)
        cal.record(1, isWide = true, medianSeamWidth = 0.060)
        cal.record(2, isWide = true, medianSeamWidth = 0.070)
        cal.record(3, isWide = true, medianSeamWidth = 0.062)
        val dblPrior = cal.currentPrior()
        assertNotNull(dblPrior)
        assertEquals(1.0, dblPrior!!.wideFraction, 1e-6)
        assertEquals(0.061, dblPrior.medianSeamWidth, 1e-6)

        // Collapsed spread gets protected
        val collapsedSpread = SeamAnatomySpreadDetector.AnalysisResult(0.45, 0.012, true, 1.35)
        assertTrue(SeamAnatomySpreadDetector.applyChapterPrior(collapsedSpread, dblPrior) < 0.25)

        // Clear single-page KEEP (e.g. A201/A153 at p=0.35) is NOT boosted to SPLIT by chapter prior
        val clearKeepSpread = SeamAnatomySpreadDetector.AnalysisResult(0.35, 0.058, true, 1.35)
        assertEquals(0.35, SeamAnatomySpreadDetector.applyChapterPrior(clearKeepSpread, dblPrior), 1e-6)

        // Borderline 2-page scan (p=0.46) with matching gutter gets gently lifted above 0.50
        val matchingTwoPage = SeamAnatomySpreadDetector.AnalysisResult(0.46, 0.058, true, 1.35)
        assertTrue(SeamAnatomySpreadDetector.applyChapterPrior(matchingTwoPage, dblPrior) > 0.54)
    }

    @Test
    fun `real manga sample parity with Python reference`() {
        val localRoot = File("/data0/tachidesk/local")
        assumeTrue(localRoot.isDirectory, "Local manga directory not present on host")

        fun runReal(relPath: String): SeamAnatomySpreadDetector.AnalysisResult {
            val file = File(localRoot, relPath)
            assumeTrue(file.isFile, "Missing test fixture: $relPath")
            val src = javax.imageio.ImageIO.read(file)!!
            val w0 = src.width
            val h0 = src.height
            val tw = SeamAnatomySpreadDetector.ANALYSIS_TARGET_WIDTH
            val th = max(1, (h0.toLong() * tw / w0).toInt())
            // Convert indexed/palette PNGs to ARGB first (matching Android ARGB_8888), then
            // progressively half-step downscale (matching Android power-of-two inSampleSize + bilinear).
            var cur = if (src.type == BufferedImage.TYPE_INT_ARGB) {
                src
            } else {
                BufferedImage(w0, h0, BufferedImage.TYPE_INT_ARGB).also { argb ->
                    val gConv = argb.createGraphics()
                    gConv.drawImage(src, 0, 0, null)
                    gConv.dispose()
                }
            }
            while (cur.width / 2 >= tw) {
                val nw = cur.width / 2
                val nh = max(1, cur.height / 2)
                val next = BufferedImage(nw, nh, BufferedImage.TYPE_INT_ARGB)
                val gStep: Graphics2D = next.createGraphics()
                gStep.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                gStep.drawImage(cur, 0, 0, nw, nh, null)
                gStep.dispose()
                cur = next
            }
            val scaled = BufferedImage(tw, th, BufferedImage.TYPE_INT_ARGB)
            val g: Graphics2D = scaled.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(cur, 0, 0, tw, th, null)
            g.dispose()
            val pixels = scaled.getRGB(0, 0, tw, th, null, 0, tw)
            return SeamAnatomySpreadDetector.analyze(pixels, tw, th, originalWidth = w0, originalHeight = h0)
        }

        val expectKeep = listOf(
            "S026" to Pair("JOJO的奇妙冒險PART7飆馬野郞/第01卷/015.png", 0.0548),
            "S027" to Pair("JOJO的奇妙冒險PART7飆馬野郞/第01卷/042.png", 0.0223),
            "S042" to Pair("剑豪生死斗/第01卷/018.png", 0.2395),
            "A201" to Pair("剑豪生死斗/第02卷/001.jpg", 0.1383),
            "A153" to Pair("JOJO的奇妙冒險PART7飆馬野郞/第21卷/056.png", 0.3493),
        )
        for ((id, spec) in expectKeep) {
            val res = runReal(spec.first)
            assertFalse(
                SeamAnatomySpreadDetector.isStitchedDoublePage(res),
                "$id should KEEP_WHOLE, got p=${res.probability}",
            )
            assertTrue(
                abs(res.probability - spec.second) < 0.15,
                "$id prob=${res.probability} drifted from Python ${spec.second}",
            )
        }

        val expectSplit = listOf(
            "S047" to Pair("噬魂师/第01卷/007.png", 0.9992),
            "S049" to Pair("噬魂师/第01卷/031.png", 0.9751),
            "S061" to Pair("明日之丈/第01卷/113.png", 0.8871),
            "S096" to Pair("铳梦/第01卷/045.png", 0.9363),
            "A084" to Pair("BLEACH/第18卷/102.png", 0.9937),
            "A171" to Pair("NOiSE/第01卷/075.png", 0.8808),
            "A208" to Pair("剑豪生死斗/第05卷/018.png", 0.8176),
            "A203" to Pair("剑豪生死斗/第03卷/021.png", 0.8333),
            "A210" to Pair("剑豪生死斗/第06卷/078.png", 0.8176),
            "A199" to Pair("剑豪生死斗/第01卷/044.png", 0.7239),
            "A184" to Pair("傀儡马戏团/第08卷/042.png", 0.9963),
            "A009" to Pair("20世纪少年/第09卷/003.png", 0.9664),
        )
        for ((id, spec) in expectSplit) {
            val res = runReal(spec.first)
            assertTrue(
                SeamAnatomySpreadDetector.isStitchedDoublePage(res),
                "$id should SPLIT, got p=${res.probability}",
            )
            assertTrue(
                abs(res.probability - spec.second) < 0.15,
                "$id prob=${res.probability} drifted from Python ${spec.second}",
            )
        }
    }
}
