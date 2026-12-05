# Double-Page Spread Detection

When **Split wide pages** and **Skip splitting double-page spreads** (`dualPageSplitSkipSpread`) are enabled in Reader Settings, Mihon decides whether each wide image (`width > height`) is a stitched two-page scan (safe to split in half) or an intentional double-page spread (keep whole).

Three mutually exclusive detection modes are available under **Skip splitting double-page spreads**:

1. **Default / Traditional (`DoublePageSpreadDetector`)** — Used when neither enhanced toggle is enabled (`ImageUtil.isWideStitchedPage`). Fast center-band gutter column variance check.
2. **Enhanced spread detection (`dualPageAdvancedSpreadDetection`)** — Second-stage structural margin check (`EnhancedSpreadImageUtil.isWideStitchedPageEnhanced` / `SpreadPageStructure`) that vetoes splits unless two framed pages are confirmed.
3. **Enhanced spread detection - exp1 (`dualPageSpreadDetectionExp1` / `增强大跨页识别-exp1`)** — Opt-in seam-anatomy detector (`SeamAnatomySpreadDetector` + `ChapterSpreadCalibrator`) tuned for clean flat/digital scans including wide blank margins, tight gutters, gray-toned panel alleys, and slightly shifted/creased spreads.

---

## Architecture of `exp1`

### 1. Single-Page Seam Anatomy (`SeamAnatomySpreadDetector`)

Each wide image is decoded and downscaled to `ANALYSIS_TARGET_WIDTH = 320` px (`ImageUtil.analyzeWidePageSpread`) and evaluated in two stages:

- **Pregate**
  - Rejects non-wide images and ultra-wide covers/obi (`aspect >= 2.0`).
  - Searches the center band (`[47.5%, 52.5%]`) for a flat light (`paper >= 170`, `mean >= paper - 40`) or dark (`mean <= 60`) column (`sd <= 18.0`, `vg <= 5.5`), with a gentle light-paper fold/tilt fallback (`paper >= 200`, `>= 4/8` strict bright bands and `>= 7/8` ink-free bands).
  - Rejects featureless empty flyleaves (`bothSidesBlank` with no panel walls or edge contrast).
- **27 Features & Physics Sign-Constrained Logistic Model**
  - **Multi-band seam geometry (8 vertical bands)**: `p12Seam`, `medSeam`, `minSideMargin`, capped `seamCollapse` (avoids penalizing wide blank half-pages), `zeroBandsFrac`, blank-aware `jitterMin` / `jitterMax`, and `irregularVoid`.
  - **Dual-span horizontal panel alleys & outer frames**: wide (`18%`, `pad = 2`) and near-seam (`8.5%`, `pad = 5`, including gray-toned flashback alleys) mismatched alley counts (`strongMisMin/Sum`, `softMisMin/Sum`), `maxUnbrokenSpan`, top/bottom `outerMarginFrac` / `outerBoth`, left/right `sideOuterBoth`, and `framedBoxSplit`.
  - **Panel walls & edge steps**: `wallMin`, `wallMax` (light and dark gutters), `stepMin`.
  - **Dual-strip shift-tolerant cross-seam continuity (`±5` px vertical shift)** across both near-edge (`gap = 2, w = 8`) and interior (`gap = 5, w = 10`) strips: `bestLumaCorr`, `maxHalfLumaCorr`, `bestRgbL1Sim`, `bestInkIoU`, `bestTexCorr`, `zeroContCut`, plus global `halfLumaDiff`.

### 2. Per-Chapter Calibration (`ChapterSpreadCalibrator` & `SpreadSplitHelper`)

Each `ReaderChapter` holds a synchronized `ChapterSpreadCalibrator` (cleared on `unref()`). When `exp1` is enabled, `SpreadSplitHelper` records portrait/wide observations and opportunistically warms up from already-ready local streams (`Page.State.Ready`) without triggering network loads.

`applyChapterPrior` adjusts the single-page logit once `>= 4` pages are observed:
- Portrait-dominant chapter (`wideFraction <= 0.25`): `-1.5` logit (protects isolated spreads).
- Double-page chapter (`wideFraction >= 0.75`) with collapsed seam (`chapterMedianSeam >= 0.035`, `ratio < 0.35`, and `p < 0.80`): `-1.2` logit.
- Double-page chapter with matching seam (`ratio >= 0.65`, `medSeam >= 0.008`, and `p >= 0.45`): `+0.4` logit (never overrides clear single-page `KEEP_WHOLE` spreads).

---

## Implementation Map

- Core detector: `core/common/src/main/kotlin/tachiyomi/core/common/util/system/SeamAnatomySpreadDetector.kt`
- Chapter calibrator: `core/common/src/main/kotlin/tachiyomi/core/common/util/system/ChapterSpreadCalibrator.kt`
- Bitmap decode & bridge: `core/common/src/main/kotlin/tachiyomi/core/common/util/system/ImageUtil.kt` (`analyzeWidePageSpread`), `EnhancedSpreadImageUtil.kt`
- Reader wiring: `ReaderChapter.kt`, `SpreadSplitHelper.kt`, `PagerPageHolder.kt`, `WebtoonPageHolder.kt`, `ReadingModePage.kt`, `ReaderPreferences.kt`, `ViewerConfig.kt`, `PagerConfig.kt`, `WebtoonConfig.kt`
- Unit & real-image parity tests: `core/common/src/test/java/tachiyomi/core/common/util/system/SeamAnatomySpreadDetectorTest.kt`
