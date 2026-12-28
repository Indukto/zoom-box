package eu.indukto.zoombox

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalOverscrollFactory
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Velocity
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
import eu.indukto.zoombox.ui.theme.UiStyle
import eu.indukto.zoombox.zoom.AspectRatio
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
    val aspectRatio by viewModel.aspectRatio.collectAsState()
    val showGalleryFrame by viewModel.showGalleryFrame.collectAsState()
    val gridMode by viewModel.gridMode.collectAsState()
    val shutterSoundEnabled by viewModel.shutterSoundEnabled.collectAsState()
    val uiStyle by viewModel.uiStyle.collectAsState()
    val doubleExposureActive by viewModel.doubleExposureActive.collectAsState()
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

    // Wash scrolled content into the page background behind the floating
    // header. The gradient keeps the content crisp while fading it out at the
    // top edge, matching the light header treatment in the reference.
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val cutoutTop = WindowInsets.displayCutout.asPaddingValues().calculateTopPadding()
    val headerInset = maxOf(statusBarTop, cutoutTop)
    val headerRowHeight = 68.dp
    val fadeEnd = headerInset + 116.dp
    val headerFade = Brush.verticalGradient(
        0f to SettingsBackground,
        0.42f to SettingsBackground.copy(alpha = 0.94f),
        0.76f to SettingsBackground.copy(alpha = 0.70f),
        1f to Color.Transparent
    )

    // Clean rubber-band overscroll for the settings list: drag past either end
    // stretches and shifts the list with resistance, then springs back. The
    // platform overscroll is turned off below so older devices (API 29-30) get
    // the same stretch instead of the old glow.
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val overscroll = remember { Animatable(0f) }
    val maxOverscroll = with(LocalDensity.current) { 48.dp.toPx() }
    // Spring back job shared by drag-release and fling-at-edge. The fling
    // completion callback settles the stretch once, without delaying the list.
    val settleJob = remember { arrayOfNulls<Job>(1) }
    val settleSpec = spring<Float>(
        dampingRatio = Spring.DampingRatioMediumBouncy,
        stiffness = Spring.StiffnessMedium
    )
    val rubberBandConnection = remember(overscroll, maxOverscroll, scope, listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val current = overscroll.value
                if (current == 0f || available.y == 0f) return Offset.Zero
                // Dragging back toward the content unwinds the stretch first.
                if ((current > 0f) == (available.y > 0f)) return Offset.Zero
                settleJob[0]?.cancel()
                val target = if (current > 0f) {
                    (current + available.y).coerceAtLeast(0f)
                } else {
                    (current + available.y).coerceAtMost(0f)
                }
                scope.launch { overscroll.snapTo(target) }
                return Offset(0f, target - current)
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (available.y == 0f) return Offset.Zero
                val current = overscroll.value
                val target = (current + available.y * 0.30f)
                    .coerceIn(-maxOverscroll, maxOverscroll)
                settleJob[0]?.cancel()
                scope.launch { overscroll.snapTo(target) }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                settleJob[0]?.cancel()
                val atEdge = (available.y > 0f && !listState.canScrollBackward) ||
                    (available.y < 0f && !listState.canScrollForward)
                if (atEdge && abs(available.y) > 120f) {
                    // Settle outside the nested-scroll callback so the edge
                    // animation cannot hold up the list's fling pipeline.
                    val kick = (available.y * 0.07f).coerceIn(-maxOverscroll, maxOverscroll)
                    settleJob[0] = scope.launch {
                        overscroll.animateTo(kick, tween(90, easing = FastOutSlowInEasing))
                        overscroll.animateTo(0f, settleSpec)
                    }
                    return available
                }
                if (overscroll.value != 0f) {
                    settleJob[0] = scope.launch { overscroll.animateTo(0f, settleSpec) }
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (overscroll.value != 0f) {
                    settleJob[0]?.cancel()
                    settleJob[0] = scope.launch { overscroll.animateTo(0f, settleSpec) }
                }
                return Velocity.Zero
            }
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
                CompositionLocalProvider(LocalOverscrollFactory provides null) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val offset = overscroll.value
                            if (offset != 0f) {
                                translationY = offset * 0.30f
                                scaleY = (1f + abs(offset) / size.height.coerceAtLeast(1f) * 0.25f)
                                    .coerceAtMost(1.08f)
                                transformOrigin = TransformOrigin(0.5f, if (offset > 0f) 0f else 1f)
                            }
                        }
                        .nestedScroll(rubberBandConnection)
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
                            ResolutionBlock(
                                selected = outputResolution,
                                onSelect = { res ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setOutputResolution(res)
                                }
                            )
                            AspectRatioBlock(
                                selected = aspectRatio,
                                onSelect = { ratio ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setAspectRatio(ratio)
                                }
                            )
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Layers,
                                label = stringResource(R.string.double_exposure_label),
                                subtitle = stringResource(R.string.double_exposure_subtitle),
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
                            GridModeBlock(
                                selected = gridMode,
                                onSelect = { mode ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setGridMode(mode)
                                }
                            )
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
                            // Same two styles as the first-run picker, so a user
                            // can switch between Glass and Material without a
                            // reinstall.
                            InterfaceStyleBlock(
                                selected = uiStyle,
                                onSelect = { style ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setUiStyle(style)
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

                }
                }

                // Progressive background fade keeps the scrolling content
                // readable while dissolving it into the header area.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(fadeEnd)
                        .background(headerFade)
                )

                // ── Floating header controls ────────────────────────────────
                // No opaque header plate: the close button and centred title
                // sit directly over the progressive fade.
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
                            .size(50.dp)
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
                            modifier = Modifier.size(27.dp)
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
                                    interactionSource = null,
                                    indication = null,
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
    helper: String? = null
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
            if (helper != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = helper,
                    fontSize = 13.sp,
                    color = SettingsTextSecondary
                )
            }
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
    Column(modifier = Modifier.fillMaxWidth()) {
        SegmentedBlockHeader(
            icon = Icons.Rounded.Tune,
            label = stringResource(R.string.resolution_section_label)
        )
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
}

@Composable
private fun InterfaceStyleBlock(
    selected: UiStyle,
    onSelect: (UiStyle) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        SegmentedBlockHeader(
            icon = when (selected) {
                UiStyle.GLASS -> Icons.Rounded.BlurOn
                UiStyle.MATERIAL -> Icons.Rounded.AutoAwesome
            },
            label = stringResource(R.string.ui_style_label)
        )
        SettingsSegmentedPill(
            options = UiStyle.entries,
            selected = selected,
            onSelect = onSelect,
            itemTag = { style -> "ui_style_chip_${style.name}" },
            compact = true
        ) { style, isSelected ->
            Text(
                text = stringResource(style.labelRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) SettingsTextPrimary else SettingsTextSecondary,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun GridModeBlock(
    selected: GridMode,
    onSelect: (GridMode) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        SegmentedBlockHeader(
            icon = Icons.Rounded.GridOn,
            label = stringResource(R.string.grid_lines_label)
        )
        SettingsSegmentedPill(
            options = GridMode.entries,
            selected = selected,
            onSelect = onSelect,
            itemTag = { mode -> "grid_mode_chip_${mode.name}" },
            compact = true
        ) { mode, isSelected ->
            Text(
                text = when (mode) {
                    GridMode.THIRDS -> stringResource(R.string.grid_mode_thirds)
                    GridMode.FOUR_BY_FOUR -> stringResource(R.string.grid_mode_four_by_four)
                    GridMode.GOLDEN_RATIO -> stringResource(R.string.grid_mode_golden_ratio)
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) SettingsTextPrimary else SettingsTextSecondary,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun AspectRatioBlock(
    selected: AspectRatio,
    onSelect: (AspectRatio) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        SegmentedBlockHeader(
            icon = Icons.Rounded.Crop,
            label = stringResource(R.string.aspect_ratio_section)
        )
        SettingsSegmentedPill(
            options = AspectRatio.entries,
            selected = selected,
            onSelect = onSelect,
            itemTag = { ratio -> "aspect_ratio_chip_${ratio.label}" },
            compact = true
        ) { ratio, isSelected ->
            Text(
                text = ratio.label,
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
