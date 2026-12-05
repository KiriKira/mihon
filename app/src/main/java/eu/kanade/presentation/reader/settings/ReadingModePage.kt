package eu.kanade.presentation.reader.settings

import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import eu.kanade.domain.manga.model.readerOrientation
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.tachiyomi.ui.reader.FoldableSystemRotation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonViewer
import mihon.app.di.appGraph
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import java.text.NumberFormat

@Composable
internal fun ColumnScope.ReadingModePage(viewModel: ReaderSettingsViewModel) {
    HeadingItem(MR.strings.pref_category_for_this_series)
    val manga by viewModel.mangaFlow.collectAsState()

    val readingMode = remember(manga) { ReadingMode.fromPreference(manga?.readingMode?.toInt()) }
    SettingsChipRow(MR.strings.pref_category_reading_mode) {
        ReadingMode.entries.map {
            FilterChip(
                selected = it == readingMode,
                onClick = { viewModel.onChangeReadingMode(it) },
                label = { Text(stringResource(it.stringRes)) },
            )
        }
    }

    val orientation = remember(manga) { ReaderOrientation.fromPreference(manga?.readerOrientation?.toInt()) }
    SettingsChipRow(MR.strings.rotation_type) {
        ReaderOrientation.entries.map {
            FilterChip(
                selected = it == orientation,
                onClick = { viewModel.onChangeOrientation(it) },
                label = { Text(stringResource(it.stringRes)) },
            )
        }
    }

    FoldableSystemRotationItem(viewModel)

    val viewer by viewModel.viewerFlow.collectAsState()
    if (viewer is WebtoonViewer) {
        WebtoonViewerSettings(viewModel)
    } else {
        PagerViewerSettings(viewModel)
    }
}

@Composable
private fun FoldableSystemRotationItem(viewModel: ReaderSettingsViewModel) {
    val activity = LocalActivity.current ?: return
    if (!activity.packageManager.hasSystemFeature("android.hardware.sensor.hinge_angle")) return

    val pref = viewModel.preferences.foldableSystemRotation
    val enabled by pref.collectAsState()
    CheckboxItem(
        label = stringResource(MR.strings.pref_foldable_system_rotation),
        checked = enabled,
        onClick = {
            pref.set(!enabled)
            if (!enabled && !Settings.System.canWrite(activity)) {
                activity.startActivity(FoldableSystemRotation.permissionIntent(activity))
            }
        },
    )
}

@Composable
private fun ColumnScope.PagerViewerSettings(viewModel: ReaderSettingsViewModel) {
    HeadingItem(MR.strings.pager_viewer)

    val navigationModePager by viewModel.preferences.navigationModePager.collectAsState()
    val pagerNavInverted by viewModel.preferences.pagerNavInverted.collectAsState()
    TapZonesItems(
        selected = navigationModePager,
        onSelect = viewModel.preferences.navigationModePager::set,
        invertMode = pagerNavInverted,
        onSelectInvertMode = viewModel.preferences.pagerNavInverted::set,
    )

    val imageScaleType by viewModel.preferences.imageScaleType.collectAsState()
    SettingsChipRow(MR.strings.pref_image_scale_type) {
        ReaderPreferences.ImageScaleType.mapIndexed { index, it ->
            FilterChip(
                selected = imageScaleType == index + 1,
                onClick = { viewModel.preferences.imageScaleType.set(index + 1) },
                label = { Text(stringResource(it)) },
            )
        }
    }

    val zoomStart by viewModel.preferences.zoomStart.collectAsState()
    SettingsChipRow(MR.strings.pref_zoom_start) {
        ReaderPreferences.ZoomStart.mapIndexed { index, it ->
            FilterChip(
                selected = zoomStart == index + 1,
                onClick = { viewModel.preferences.zoomStart.set(index + 1) },
                label = { Text(stringResource(it)) },
            )
        }
    }

    CheckboxItem(
        label = stringResource(MR.strings.pref_crop_borders),
        pref = viewModel.preferences.cropBorders,
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_landscape_zoom),
        pref = viewModel.preferences.landscapeZoom,
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_foldable_cutout_avoidance),
        pref = viewModel.preferences.foldableCutoutAvoidance,
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_navigate_pan),
        pref = viewModel.preferences.navigateToPan,
    )

    val dualPageSplitPaged by viewModel.preferences.dualPageSplitPaged.collectAsState()
    CheckboxItem(
        label = stringResource(MR.strings.pref_dual_page_split),
        pref = viewModel.preferences.dualPageSplitPaged,
    )

    if (dualPageSplitPaged) {
        CheckboxItem(
            label = stringResource(MR.strings.pref_dual_page_invert),
            pref = viewModel.preferences.dualPageInvertPaged,
        )
        val skipSpread by viewModel.preferences.dualPageSplitSkipSpread.collectAsState()
        CheckboxItem(
            label = stringResource(MR.strings.pref_dual_page_skip_spread),
            pref = viewModel.preferences.dualPageSplitSkipSpread,
        )
        if (skipSpread) {
            val advancedSpread by viewModel.preferences.dualPageAdvancedSpreadDetection.collectAsState()
            val exp1Spread by viewModel.preferences.dualPageSpreadDetectionExp1.collectAsState()
            CheckboxItem(
                label = stringResource(MR.strings.pref_dual_page_advanced_spread_detection),
                checked = advancedSpread,
                onClick = {
                    val enabled = !advancedSpread
                    viewModel.preferences.dualPageAdvancedSpreadDetection.set(enabled)
                    if (enabled) viewModel.preferences.dualPageSpreadDetectionExp1.set(false)
                },
            )
            CheckboxItem(
                label = stringResource(MR.strings.pref_dual_page_spread_detection_exp1),
                checked = exp1Spread,
                onClick = {
                    val enabled = !exp1Spread
                    viewModel.preferences.dualPageSpreadDetectionExp1.set(enabled)
                    if (enabled) viewModel.preferences.dualPageAdvancedSpreadDetection.set(false)
                },
            )
        }
    }

    val pageAutoRotate by viewModel.preferences.pageAutoRotatePaged.collectAsState()
    val pageForceUpright by viewModel.preferences.pageForceUprightPaged.collectAsState()
    CheckboxItem(
        label = stringResource(MR.strings.pref_page_auto_rotate),
        checked = pageAutoRotate,
        onClick = {
            val enabled = !pageAutoRotate
            viewModel.preferences.pageAutoRotatePaged.set(enabled)
            if (enabled) viewModel.preferences.pageForceUprightPaged.set(false)
        },
    )
    CheckboxItem(
        label = stringResource(MR.strings.pref_page_force_upright),
        checked = pageForceUpright,
        onClick = {
            val enabled = !pageForceUpright
            viewModel.preferences.pageForceUprightPaged.set(enabled)
            if (enabled) viewModel.preferences.pageAutoRotatePaged.set(false)
        },
    )
}

@Composable
private fun ColumnScope.WebtoonViewerSettings(viewModel: ReaderSettingsViewModel) {
    val numberFormat = remember { NumberFormat.getPercentInstance() }

    HeadingItem(MR.strings.webtoon_viewer)

    val navigationModeWebtoon by viewModel.preferences.navigationModeWebtoon.collectAsState()
    val webtoonNavInverted by viewModel.preferences.webtoonNavInverted.collectAsState()
    TapZonesItems(
        selected = navigationModeWebtoon,
        onSelect = viewModel.preferences.navigationModeWebtoon::set,
        invertMode = webtoonNavInverted,
        onSelectInvertMode = viewModel.preferences.webtoonNavInverted::set,
    )

    val webtoonSidePadding by viewModel.preferences.webtoonSidePadding.collectAsState()
    SliderItem(
        value = webtoonSidePadding,
        valueRange = ReaderPreferences.let { it.WEBTOON_PADDING_MIN..it.WEBTOON_PADDING_MAX },
        label = stringResource(MR.strings.pref_webtoon_side_padding),
        valueString = numberFormat.format(webtoonSidePadding / 100f),
        onChange = {
            viewModel.preferences.webtoonSidePadding.set(it)
        },
        pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_crop_borders),
        pref = viewModel.preferences.cropBordersWebtoon,
    )

    val dualPageSplitWebtoon by viewModel.preferences.dualPageSplitWebtoon.collectAsState()
    CheckboxItem(
        label = stringResource(MR.strings.pref_dual_page_split),
        pref = viewModel.preferences.dualPageSplitWebtoon,
    )

    if (dualPageSplitWebtoon) {
        val skipSpread by viewModel.preferences.dualPageSplitSkipSpread.collectAsState()
        CheckboxItem(
            label = stringResource(MR.strings.pref_dual_page_skip_spread),
            pref = viewModel.preferences.dualPageSplitSkipSpread,
        )
        if (skipSpread) {
            val advancedSpread by viewModel.preferences.dualPageAdvancedSpreadDetection.collectAsState()
            val exp1Spread by viewModel.preferences.dualPageSpreadDetectionExp1.collectAsState()
            CheckboxItem(
                label = stringResource(MR.strings.pref_dual_page_advanced_spread_detection),
                checked = advancedSpread,
                onClick = {
                    val enabled = !advancedSpread
                    viewModel.preferences.dualPageAdvancedSpreadDetection.set(enabled)
                    if (enabled) viewModel.preferences.dualPageSpreadDetectionExp1.set(false)
                },
            )
            CheckboxItem(
                label = stringResource(MR.strings.pref_dual_page_spread_detection_exp1),
                checked = exp1Spread,
                onClick = {
                    val enabled = !exp1Spread
                    viewModel.preferences.dualPageSpreadDetectionExp1.set(enabled)
                    if (enabled) viewModel.preferences.dualPageAdvancedSpreadDetection.set(false)
                },
            )
        }
        CheckboxItem(
            label = stringResource(MR.strings.pref_dual_page_invert),
            pref = viewModel.preferences.dualPageInvertWebtoon,
        )
    }

    val pageAutoRotate by viewModel.preferences.pageAutoRotateWebtoon.collectAsState()
    val pageForceUpright by viewModel.preferences.pageForceUprightWebtoon.collectAsState()
    CheckboxItem(
        label = stringResource(MR.strings.pref_page_auto_rotate),
        checked = pageAutoRotate,
        onClick = {
            val enabled = !pageAutoRotate
            viewModel.preferences.pageAutoRotateWebtoon.set(enabled)
            if (enabled) viewModel.preferences.pageForceUprightWebtoon.set(false)
        },
    )
    CheckboxItem(
        label = stringResource(MR.strings.pref_page_force_upright),
        checked = pageForceUpright,
        onClick = {
            val enabled = !pageForceUpright
            viewModel.preferences.pageForceUprightWebtoon.set(enabled)
            if (enabled) viewModel.preferences.pageAutoRotateWebtoon.set(false)
        },
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_double_tap_zoom),
        pref = viewModel.preferences.webtoonDoubleTapZoomEnabled,
    )
    CheckboxItem(
        label = stringResource(MR.strings.pref_webtoon_disable_zoom_out),
        pref = viewModel.preferences.webtoonDisableZoomOut,
    )
}

@Composable
private fun ColumnScope.TapZonesItems(
    selected: Int,
    onSelect: (Int) -> Unit,
    invertMode: ReaderPreferences.TappingInvertMode,
    onSelectInvertMode: (ReaderPreferences.TappingInvertMode) -> Unit,
) {
    SettingsChipRow(MR.strings.pref_viewer_nav) {
        ReaderPreferences.TapZones.mapIndexed { index, it ->
            FilterChip(
                selected = selected == index,
                onClick = { onSelect(index) },
                label = { Text(stringResource(it)) },
            )
        }
    }

    if (selected != 5) {
        SettingsChipRow(MR.strings.pref_read_with_tapping_inverted) {
            ReaderPreferences.TappingInvertMode.entries.map {
                FilterChip(
                    selected = it == invertMode,
                    onClick = { onSelectInvertMode(it) },
                    label = { Text(stringResource(it.titleRes)) },
                )
            }
        }
    }
}
