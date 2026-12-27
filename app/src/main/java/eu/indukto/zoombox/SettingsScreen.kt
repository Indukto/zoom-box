package eu.indukto.zoombox

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import eu.indukto.zoombox.zoom.CaptureExtension

// =====================================================================================
// Full-screen Settings page — light frosted-minimal palette
// =====================================================================================
// Built from custom rows, pill segmented controls and a hand-rolled switch so the
// page keeps its light frosted-minimal look regardless of the system dark/light
// setting. Every persisted ViewModel preference that affects capture is surfaced
// here — not just the original four rows — so the viewfinder quick-toggles and
// this page can never drift apart.

private val SettingsBackground = Color(0xFFFAF9F9)
private val SettingsCardFill = Color.White.copy(alpha = 0.90f)
private val SettingsCardBorder = Color(0xFFD4D4D4).copy(alpha = 0.50f)
private val SettingsDividerColor = Color(0xFFD4D4D4).copy(alpha = 0.40f)
private val SettingsTextPrimary = Color(0xFF1E1E1E)
private val SettingsTextSecondary = Color(0xFF525252)
private val SettingsPillTrack = Color(0xFFE2E1E1)
private val SettingsSwitchOffTrack = Color(0xFFD9D9D9)
private val SettingsSwitchOffBorder = Color(0xFFD4D4D4)
private val SettingsBadgeFill = Color(0xFFE2E1E1)

private val SettingsCardShape = RoundedCornerShape(24.dp)

private val SettingsLightColorScheme = lightColorScheme(
    primary = SettingsTextPrimary,
    onPrimary = Color.White,
    primaryContainer = SettingsBadgeFill,
    onPrimaryContainer = SettingsTextPrimary,
    secondary = SettingsTextSecondary,
    onSecondary = Color.White,
    secondaryContainer = SettingsBadgeFill,
    onSecondaryContainer = SettingsTextPrimary,
    background = SettingsBackground,
    onBackground = SettingsTextPrimary,
    surface = SettingsBackground,
    onSurface = SettingsTextPrimary,
    surfaceVariant = SettingsPillTrack,
    onSurfaceVariant = SettingsTextSecondary,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = SettingsBackground,
    surfaceContainer = SettingsCardFill,
    surfaceContainerHigh = SettingsCardFill,
    surfaceContainerHighest = SettingsPillTrack,
    outline = SettingsCardBorder,
    outlineVariant = SettingsDividerColor
)

@Composable
fun SettingsScreen(
    viewModel: CameraViewModel,
    onClose: () -> Unit
) {
    // Intercept system back to dismiss the settings page back to the camera.
    BackHandler(onBack = onClose)

    // Pin this subtree to the light frosted palette regardless of the system
    // light/dark setting. Shapes and typography pass through from the outer
    // theme so Material text/buttons/ripple render cleanly on the light surface.
    MaterialTheme(
        colorScheme = SettingsLightColorScheme,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography
    ) {
        SettingsContent(viewModel = viewModel, onClose = onClose)
    }
}

/**
 * The settings page body. Rendered inside the light frosted [MaterialTheme]
 * pin in [SettingsScreen], so Material text and buttons always resolve to the
 * light palette.
 */
@Composable
private fun SettingsContent(
    viewModel: CameraViewModel,
    onClose: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current

    val rawModeEnabled by viewModel.rawModeEnabled.collectAsState()
    val rawAvailableForCurrentLens by viewModel.rawAvailableForCurrentLens.collectAsState()
    val isFrontCamera by viewModel.isFrontCamera.collectAsState()
    val outputResolution by viewModel.outputResolution.collectAsState()
    val showGalleryFrame by viewModel.showGalleryFrame.collectAsState()
    val showGridLines by viewModel.showGridLines.collectAsState()
    val shutterSoundEnabled by viewModel.shutterSoundEnabled.collectAsState()
    val doubleExposureActive by viewModel.doubleExposureActive.collectAsState()
    // No ghost yet means the effect is armed but has nothing to blend with:
    // the first shot after switching it on is a normal one. Say so rather
    // than letting the user conclude the toggle did nothing.
    val doubleExposureHasGhost by viewModel.doubleExposureHasGhost.collectAsState()
    val selfTimerMode by viewModel.selfTimerMode.collectAsState()
    val flashMode by viewModel.flashMode.collectAsState()
    val activeExtension by viewModel.activeExtension.collectAsState()
    val availableExtensions by viewModel.availableExtensions.collectAsState()
    val extensionsProbeDone by viewModel.extensionsProbeDone.collectAsState()

    // Legal overlays (Privacy / Licenses) are rendered on top of the
    // settings page; null means none is open.
    var legalPage by remember { mutableStateOf<LegalPage?>(null) }

    val rawEnabled = rawAvailableForCurrentLens && !isFrontCamera

    // OEM extensions: only worth a section when the device actually offers a
    // choice beyond "Off". Otherwise the card would be a single disabled chip.
    val extensionOptions = CaptureExtension.userSelectable
        .filter { it == CaptureExtension.NONE || it in availableExtensions }
    val showExtensionSection = extensionsProbeDone && extensionOptions.size > 1

    // Progressive blur header: keep the blur fixed through the close control,
    // then fade it below the button. A radius under Haze's Android blur cap
    // avoids the scaled fallback that can shimmer while the list scrolls.
    val hazeState = rememberHazeState()
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val cutoutTop = WindowInsets.displayCutout.asPaddingValues().calculateTopPadding()
    val headerInset = maxOf(statusBarTop, cutoutTop)
    val headerRowHeight = 68.dp
    // The close button ends 58 dp into the header row (48 dp circle + 10 dp
    // top padding). Leave a small clear gap under it before the blur fades.
    val blurHold = headerInset + 66.dp
    val blurEnd = blurHold + 34.dp
    val holdFraction = (blurHold / blurEnd).coerceIn(0f, 1f)
    val blurMask = remember(holdFraction, blurEnd, density) {
        // Smoothstep falloff sampled into stops: keeps the blur dense near the
        // top and lets it dissolve gradually instead of a linear haze band.
        val stops = buildList {
            add(0f to Color.Black)
            add(holdFraction to Color.Black)
            val steps = 12
            for (i in 1..steps) {
                val t = i / steps.toFloat()
                val eased = 1f - (t * t * (3f - 2f * t))
                add((holdFraction + (1f - holdFraction) * t) to Color.Black.copy(alpha = eased))
            }
        }.toTypedArray()
        with(density) {
            Brush.verticalGradient(
                *stops,
                startY = 0f,
                endY = blurEnd.toPx()
            )
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = SettingsBackground
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // ── Scrollable body ─────────────────────────────────────────
                // navigationBarsPadding keeps the last card clear of the system
                // bar on edge-to-edge devices; top contentPadding reserves room
                // for the floating header controls over the blur scrim.
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .hazeSource(hazeState)
                        .navigationBarsPadding()
                        .testTag("settings_list"),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = headerInset + headerRowHeight + 4.dp,
                        bottom = 24.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // ── CAPTURE ───────────────────────────────────────────────
                    item {
                        SectionHeader(text = stringResource(R.string.capture_section))
                        SettingsCard {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.CameraAlt,
                                label = stringResource(R.string.raw_format_label),
                                subtitle = null,
                                checked = rawModeEnabled,
                                enabled = rawEnabled,
                                testTag = "raw_format_switch",
                                onCheckedChange = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.toggleRawMode()
                                }
                            )
                            CardDivider()
                            ResolutionBlock(
                                selected = outputResolution,
                                onSelect = { res ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setOutputResolution(res)
                                }
                            )
                            CardDivider()
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Layers,
                                label = stringResource(R.string.double_exposure_label),
                                subtitle = if (doubleExposureActive && !doubleExposureHasGhost) {
                                    stringResource(R.string.double_exposure_subtitle_warming)
                                } else {
                                    stringResource(R.string.double_exposure_subtitle)
                                },
                                checked = doubleExposureActive,
                                enabled = true,
                                testTag = "double_exposure_switch",
                                onCheckedChange = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setDoubleExposureEnabled(!doubleExposureActive)
                                }
                            )
                        }
                    }

                    // ── ENHANCE (OEM extensions, only when there is a choice) ──
                    if (showExtensionSection) {
                        item {
                            SectionHeader(text = stringResource(R.string.enhance_section))
                            SettingsCard {
                                ExtensionBlock(
                                    options = extensionOptions,
                                    selected = activeExtension,
                                    onSelect = { ext ->
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        viewModel.setExtension(ext)
                                    }
                                )
                            }
                        }
                    }

                    // ── VIEWFINDER ────────────────────────────────────────────
                    item {
                        SectionHeader(text = stringResource(R.string.viewfinder_section))
                        SettingsCard {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.GridOn,
                                label = stringResource(R.string.grid_lines_label),
                                subtitle = stringResource(R.string.grid_lines_subtitle),
                                checked = showGridLines,
                                enabled = true,
                                testTag = "grid_lines_switch",
                                onCheckedChange = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.toggleGridLines()
                                }
                            )
                            CardDivider()
                            SettingsSwitchRow(
                                icon = Icons.AutoMirrored.Rounded.VolumeUp,
                                label = stringResource(R.string.shutter_sound_label),
                                subtitle = stringResource(R.string.shutter_sound_subtitle),
                                checked = shutterSoundEnabled,
                                enabled = true,
                                testTag = "shutter_sound_switch",
                                onCheckedChange = { enabled ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setShutterSoundEnabled(enabled)
                                }
                            )
                            CardDivider()
                            SelfTimerBlock(
                                selected = selfTimerMode,
                                onSelect = { mode ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setSelfTimerMode(mode)
                                }
                            )
                            CardDivider()
                            FlashBlock(
                                selected = flashMode,
                                onSelect = { mode ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setFlashMode(mode)
                                }
                            )
                        }
                    }

                    // ── GALLERY ───────────────────────────────────────────────
                    item {
                        SectionHeader(text = stringResource(R.string.gallery_section))
                        SettingsCard {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.PhotoLibrary,
                                label = stringResource(R.string.photo_frame_label),
                                subtitle = stringResource(R.string.photo_frame_subtitle),
                                checked = showGalleryFrame,
                                enabled = true,
                                testTag = "gallery_frame_switch",
                                onCheckedChange = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.toggleGalleryFrame()
                                }
                            )
                        }
                    }

                    // ── ABOUT ─────────────────────────────────────────────────
                    item {
                        SectionHeader(text = stringResource(R.string.about_section))
                        SettingsCard {
                            SettingsInfoRow(
                                icon = Icons.Rounded.Info,
                                label = stringResource(R.string.app_version_label),
                                value = AppVersion.display,
                                testTag = "about_version_row"
                            )
                            CardDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = SettingsTextPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(14.dp))
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.reset_settings_label),
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = SettingsTextPrimary,
                                        softWrap = true,
                                        overflow = TextOverflow.Visible
                                    )
                                    Text(
                                        text = stringResource(R.string.reset_settings_subtitle),
                                        fontSize = 13.sp,
                                        color = SettingsTextSecondary,
                                        softWrap = true,
                                        overflow = TextOverflow.Visible
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        viewModel.resetSettingsToDefaults()
                                    },
                                    modifier = Modifier.testTag("reset_settings_button"),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.reset_settings_action),
                                        color = SettingsTextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            CardDivider()
                            // One-tap diagnostics for GitHub issues: copies the
                            // device, lens catalog and current settings as
                            // Markdown, so a report arrives with the hardware
                            // context the "tested devices" table needs. The
                            // report carries no identifiers, location or photo
                            // content, which is why a plain clipboard copy
                            // (confirmed by Toast) is sufficient.
                            SettingsNavRow(
                                icon = Icons.Rounded.BugReport,
                                label = stringResource(R.string.bug_report_label),
                                subtitle = stringResource(R.string.bug_report_subtitle),
                                testTag = "copy_bug_report_button",
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val report = formatBugReport(collectBugReportSnapshot(context, viewModel))
                                    if (copyBugReportToClipboard(context, report)) {
                                        Toast.makeText(context, R.string.bug_report_copied, Toast.LENGTH_LONG).show()
                                    }
                                }
                            )
                        }
                    }

                    // ── LEGAL (GDPR privacy + open-source disclosures) ─────
                    item {
                        SectionHeader(text = stringResource(R.string.legal_section))
                        SettingsCard {
                            SettingsNavRow(
                                icon = Icons.Rounded.PrivacyTip,
                                label = stringResource(R.string.settings_privacy_label),
                                subtitle = stringResource(R.string.settings_privacy_subtitle),
                                testTag = "legal_privacy_row",
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    legalPage = LegalPage.Privacy
                                }
                            )
                            CardDivider()
                            SettingsNavRow(
                                icon = Icons.Rounded.Gavel,
                                label = stringResource(R.string.settings_licenses_label),
                                subtitle = stringResource(R.string.settings_licenses_subtitle),
                                testTag = "legal_licenses_row",
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    legalPage = LegalPage.Licenses
                                }
                            )
                        }
                    }

                    item {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.zoom_camera_footer),
                            color = SettingsTextSecondary,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp)
                        )
                    }
                }

                // Progressive blur scrim: full-strength blur behind the status
                // bar and header row, easing to clear below the controls so
                // scrolled cards melt into the top edge instead of clipping
                // against an opaque plate.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(blurEnd)
                        .hazeEffect(
                            state = hazeState,
                            style = HazeStyle(
                                backgroundColor = Color.Transparent,
                                tints = listOf(HazeTint(SettingsBackground.copy(alpha = 0.28f))),
                                blurRadius = 24.dp,
                                noiseFactor = 0f
                            )
                        ) {
                            // Alpha mask rather than Haze's RuntimeShader
                            // progressive mode: same blurred-to-sharp fade,
                            // and it renders in Robolectric's graphics too.
                            mask = blurMask
                        }
                )

                // ── Floating header controls ────────────────────────────────
                // No opaque header plate: the close button and centred title
                // sit directly over the progressive blur.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .displayCutoutPadding()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .size(48.dp)
                            .shadow(
                                elevation = 2.dp,
                                shape = CircleShape,
                                clip = false,
                                ambientColor = Color.Black.copy(alpha = 0.08f),
                                spotColor = Color.Black.copy(alpha = 0.12f)
                            )
                            .clip(CircleShape)
                            .background(Color.White, CircleShape)
                            .border(1.dp, SettingsCardBorder, CircleShape)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onClose()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.close_settings_desc),
                            tint = SettingsTextPrimary,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Text(
                        text = stringResource(R.string.settings_label),
                        color = SettingsTextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
            }
        }

        // Legal pages render above the entire settings surface (opaque),
        // mirroring how SettingsScreen itself overlays the camera.
        legalPage?.let { page ->
            LegalScreen(page = page, onClose = { legalPage = null })
        }
    }
}

// ── Building blocks ─────────────────────────────────────────────────────────

private fun String.toSentenceCase(): String =
    if (this == uppercase()) {
        lowercase().replaceFirstChar { it.titlecase() }
    } else {
        this
    }

/**
 * Navigation row: same geometry as [SettingsSwitchRow] but with a trailing
 * chevron instead of a switch — used by the Legal section for Privacy /
 * Licenses entries that open full-screen disclosures.
 */
@Composable
private fun SettingsNavRow(
    icon: ImageVector,
    label: String,
    subtitle: String,
    testTag: String,
    onClick: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            }
            .testTag(testTag)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = SettingsTextPrimary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = SettingsTextPrimary
            )
            Text(
                text = subtitle,
                fontSize = 13.sp,
                color = SettingsTextSecondary
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = SettingsTextSecondary,
            modifier = Modifier.size(20.dp)
        )
    }
}

/**
 * Sentence-case section header above each grouped card. Uppercase resource
 * strings are softened to sentence case so the page reads calm rather than
 * shouting.
 */
@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text.toSentenceCase(),
        color = SettingsTextSecondary,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        modifier = Modifier.padding(start = 6.dp, top = 16.dp, bottom = 8.dp)
    )
}

/**
 * Rounded frosted card grouping related rows. One card per section keeps the
 * page scannable — the previous flat list of identical rows blurred the
 * Capture / Gallery boundary.
 */
@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(
                elevation = 4.dp,
                shape = SettingsCardShape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.08f),
                spotColor = Color.Black.copy(alpha = 0.12f)
            )
            .clip(SettingsCardShape)
            .background(SettingsCardFill, SettingsCardShape)
            .border(1.dp, SettingsCardBorder, SettingsCardShape)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            content = { content() }
        )
    }
}

@Composable
private fun CardDivider() {
    HorizontalDivider(
        thickness = 1.dp,
        color = SettingsDividerColor
    )
}

/**
 * Hand-rolled pill switch matching the frosted design: OFF shows a grey track
 * with a dark thumb on the left, ON fills the track with the primary ink and
 * slides a white thumb to the right.
 */
@Composable
private fun SettingsToggleSwitch(
    checked: Boolean,
    enabled: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 28.dp else 4.dp,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "settings_switch_thumb"
    )
    val trackColor by animateColorAsState(
        targetValue = if (checked) SettingsTextPrimary else SettingsSwitchOffTrack,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "settings_switch_track"
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) Color.White else SettingsTextSecondary,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "settings_switch_thumb_color"
    )

    Box(
        modifier = Modifier
            .size(width = 56.dp, height = 32.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(CircleShape)
            .background(trackColor, CircleShape)
            .then(
                if (checked) {
                    Modifier
                } else {
                    Modifier.border(1.dp, SettingsSwitchOffBorder, CircleShape)
                }
            )
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .testTag(testTag),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(24.dp)
                .shadow(
                    elevation = if (checked) 2.dp else 1.dp,
                    shape = CircleShape,
                    clip = false
                )
                .background(thumbColor, CircleShape)
        )
    }
}

/**
 * Frosted settings row: leading icon, title + optional subtitle and a trailing
 * [SettingsToggleSwitch]. The whole row is tappable to toggle when enabled and
 * dims when disabled.
 */
@Composable
private fun SettingsSwitchRow(
    icon: ImageVector,
    label: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onCheckedChange(!checked)
            }
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) SettingsTextPrimary else SettingsTextSecondary.copy(alpha = 0.5f),
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled) SettingsTextPrimary else SettingsTextPrimary.copy(alpha = 0.45f)
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    color = if (enabled) SettingsTextSecondary else SettingsTextSecondary.copy(alpha = 0.5f)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        SettingsToggleSwitch(
            checked = checked,
            enabled = enabled,
            testTag = testTag,
            onCheckedChange = onCheckedChange
        )
    }
}

/**
 * Non-interactive info row (e.g. app version): same geometry as the switch
 * rows, with a value badge as trailing content instead of a switch.
 */
@Composable
private fun SettingsInfoRow(
    icon: ImageVector,
    label: String,
    value: String,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = SettingsTextPrimary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Text(
            text = label,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            color = SettingsTextPrimary,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Surface(
            color = SettingsBadgeFill,
            shape = RoundedCornerShape(999.dp)
        ) {
            Text(
                text = value,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = SettingsTextPrimary,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }
}

/**
 * Frosted pill segmented control shared by every single-choice picker. The
 * active segment is a white pill with a soft shadow inside the track pill;
 * there are no checkmark icons so the labels stay calm and legible.
 */
@Composable
private fun <T> SettingsSegmentedPill(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    itemTag: (T) -> String,
    compact: Boolean = true,
    itemContent: @Composable (item: T, isSelected: Boolean) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (compact) 58.dp else 66.dp)
                .clip(CircleShape)
                .background(SettingsPillTrack, CircleShape)
                .border(1.dp, SettingsCardBorder, CircleShape)
                .padding(6.dp)
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val itemWidth = maxWidth / options.size
                val selectedIndex = options.indexOf(selected).coerceAtLeast(0)
                // Single sliding white pill behind the labels instead of each
                // option blinking its own background on tap: the active pill
                // glides between segments like a real slider thumb.
                val indicatorOffset by animateDpAsState(
                    targetValue = itemWidth * selectedIndex.toFloat(),
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    ),
                    label = "settings_pill_indicator"
                )
                Box(
                    modifier = Modifier
                        .offset(x = indicatorOffset)
                        .width(itemWidth)
                        .fillMaxHeight()
                        .shadow(
                            elevation = 2.dp,
                            shape = CircleShape,
                            clip = false,
                            ambientColor = Color.Black.copy(alpha = 0.08f),
                            spotColor = Color.Black.copy(alpha = 0.12f)
                        )
                        .clip(CircleShape)
                        .background(Color.White, CircleShape)
                )
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    options.forEach { item ->
                        val isSelected = item == selected
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .selectable(
                                    selected = isSelected,
                                    role = Role.Tab,
                                    onClick = { if (!isSelected) onSelect(item) }
                                )
                                .testTag(itemTag(item)),
                            contentAlignment = Alignment.Center
                        ) {
                            itemContent(item, isSelected)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Segmented block header: icon + label + helper line, shared by the
 * resolution / aspect / timer / flash / extension pickers so every
 * single-choice control reads as one family.
 */
@Composable
private fun SegmentedBlockHeader(
    icon: ImageVector,
    label: String,
    helper: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = SettingsTextPrimary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = SettingsTextPrimary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = helper,
                fontSize = 13.sp,
                color = SettingsTextSecondary
            )
        }
    }
}

/**
 * Photo-quality picker: soft 0.8 MP digicam vs fast 3 MP vs full sensor
 * resolution. Segmented (not the old Switch) so all options and their
 * trade-off are visible at a glance — the previous "Save at full resolution"
 * toggle hid what "off" meant.
 */
@Composable
private fun ResolutionBlock(
    selected: OutputResolution,
    onSelect: (OutputResolution) -> Unit
) {
    val options = listOf(
        OutputResolution.VINTAGE_DIGICAM,
        OutputResolution.THREE_MEGAPIXEL,
        OutputResolution.FULL
    )
    // No header above the row: each chip already carries its title + vibe
    // label, so the icon/label/helper block was redundant chrome.
    SettingsSegmentedPill(
        options = options,
        selected = selected,
        onSelect = onSelect,
        itemTag = { res ->
            when (res) {
                OutputResolution.FULL -> "resolution_chip_FULL"
                OutputResolution.THREE_MEGAPIXEL -> "resolution_chip_FAST"
                OutputResolution.VINTAGE_DIGICAM -> "resolution_chip_VINTAGE"
            }
        },
        compact = false
    ) { res, isSelected ->
        // Two-line chip: MP value on top, vibe below. Each half is a short
        // single-line string, so no chip ever wraps mid-label on narrow
        // screens / long German words.
        val titleRes = when (res) {
            OutputResolution.FULL -> R.string.resolution_full_title
            OutputResolution.THREE_MEGAPIXEL -> R.string.resolution_fast_title
            OutputResolution.VINTAGE_DIGICAM -> R.string.resolution_vintage_title
        }
        val subRes = when (res) {
            OutputResolution.FULL -> R.string.resolution_full_sub
            OutputResolution.THREE_MEGAPIXEL -> R.string.resolution_fast_sub
            OutputResolution.VINTAGE_DIGICAM -> R.string.resolution_vintage_sub
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(titleRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = if (isSelected) SettingsTextPrimary else SettingsTextSecondary,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(subRes),
                fontSize = 12.sp,
                color = SettingsTextSecondary,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Self-timer picker (Off / 3s / 10s). Lives in Settings as well as on the
 * viewfinder aux row so users who never discover the bottom-deck button can
 * still find the timer — both controls write the same StateFlow.
 */
@Composable
private fun SelfTimerBlock(
    selected: Int,
    onSelect: (Int) -> Unit
) {
    val options = listOf(0, 3, 10)
    val helper = if (selected == 0) {
        stringResource(R.string.self_timer_desc_off)
    } else {
        stringResource(R.string.self_timer_desc_on, selected)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        SegmentedBlockHeader(
            icon = Icons.Rounded.Timer,
            label = stringResource(R.string.self_timer_label),
            helper = helper
        )
        SettingsSegmentedPill(
            options = options,
            selected = selected,
            onSelect = onSelect,
            itemTag = { mode -> "self_timer_chip_$mode" },
            compact = true
        ) { mode, isSelected ->
            Text(
                text = if (mode == 0) {
                    stringResource(R.string.self_timer_off)
                } else {
                    stringResource(R.string.self_timer_seconds, mode)
                },
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) SettingsTextPrimary else SettingsTextSecondary,
                maxLines = 1
            )
        }
    }
}

/**
 * Flash-mode picker (Auto / On / Off) mirroring the viewfinder flash button.
 * Segmented here because the aux button's cycle order (Auto → On → Off) is
 * undiscoverable — this spells the three states out.
 */
@Composable
private fun FlashBlock(
    selected: Int,
    onSelect: (Int) -> Unit
) {
    val options = listOf(0, 1, 2)
    val helper = when (selected) {
        1 -> stringResource(R.string.flash_desc_on)
        2 -> stringResource(R.string.flash_desc_off)
        else -> stringResource(R.string.flash_desc_auto)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        SegmentedBlockHeader(
            icon = Icons.Rounded.FlashOn,
            label = stringResource(R.string.flash_label_settings),
            helper = helper
        )
        SettingsSegmentedPill(
            options = options,
            selected = selected,
            onSelect = onSelect,
            itemTag = { mode -> "flash_chip_$mode" },
            compact = true
        ) { mode, isSelected ->
            Text(
                text = when (mode) {
                    1 -> stringResource(R.string.flash_on)
                    2 -> stringResource(R.string.flash_off)
                    else -> stringResource(R.string.flash_auto)
                },
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) SettingsTextPrimary else SettingsTextSecondary,
                maxLines = 1
            )
        }
    }
}

/**
 * OEM extension picker (Off / HDR / Blur / Auto). Only composed when the
 * device probes more than NONE, so Pixel-style devices without extensions
 * never see a dead single-chip row.
 */
@Composable
private fun ExtensionBlock(
    options: List<CaptureExtension>,
    selected: CaptureExtension,
    onSelect: (CaptureExtension) -> Unit
) {
    val helper = when (selected) {
        CaptureExtension.HDR -> stringResource(R.string.extension_subtitle_hdr)
        CaptureExtension.BOKEH -> stringResource(R.string.extension_subtitle_bokeh)
        CaptureExtension.AUTO -> stringResource(R.string.extension_subtitle_auto)
        CaptureExtension.FACE_RETOUCH -> stringResource(R.string.extension_subtitle_auto)
        CaptureExtension.NONE -> stringResource(R.string.extension_subtitle_none)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        SegmentedBlockHeader(
            icon = Icons.Rounded.Tune,
            label = stringResource(R.string.extension_label),
            helper = helper
        )
        SettingsSegmentedPill(
            options = options,
            selected = selected,
            onSelect = onSelect,
            itemTag = { ext -> "extension_chip_${ext.name}" },
            compact = true
        ) { ext, isSelected ->
            Text(
                text = when (ext) {
                    CaptureExtension.HDR -> stringResource(R.string.extension_hdr)
                    CaptureExtension.BOKEH -> stringResource(R.string.extension_bokeh)
                    CaptureExtension.AUTO -> stringResource(R.string.extension_auto)
                    CaptureExtension.FACE_RETOUCH -> stringResource(R.string.extension_auto)
                    CaptureExtension.NONE -> stringResource(R.string.extension_none)
                },
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) SettingsTextPrimary else SettingsTextSecondary,
                maxLines = 1
            )
        }
    }
}
