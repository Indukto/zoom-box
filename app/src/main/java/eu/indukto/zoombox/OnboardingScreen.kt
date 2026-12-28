package eu.indukto.zoombox

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.indukto.zoombox.ui.theme.Inter
import eu.indukto.zoombox.ui.theme.UiStyle
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

// =====================================================================================
// First-run setup — same light frosted-minimal palette as SettingsScreen
// =====================================================================================
// Mirrors the Settings palette on purpose: the setup screen is the first surface a
// user sees, and the Settings page they open later should read as the same product.
// The palette is pinned inside a local MaterialTheme so the page stays crisp in
// system dark mode.

private val OnboardingBackground = Color(0xFFFAF9F9)
private val OnboardingCardFill = Color.White.copy(alpha = 0.90f)
private val OnboardingCardBorder = Color(0xFFD4D4D4).copy(alpha = 0.50f)
private val OnboardingDividerColor = Color(0xFFD4D4D4).copy(alpha = 0.40f)
private val OnboardingTextPrimary = Color(0xFF1E1E1E)
private val OnboardingTextSecondary = Color(0xFF525252)
private val OnboardingPillTrack = Color(0xFFE2E1E1)
private val OnboardingBadgeFill = Color(0xFFE2E1E1)

private val OnboardingCardShape = RoundedCornerShape(24.dp)
private val OnboardingPillShape = RoundedCornerShape(999.dp)

private val OnboardingLightColorScheme = lightColorScheme(
    primary = OnboardingTextPrimary,
    onPrimary = Color.White,
    primaryContainer = OnboardingBadgeFill,
    onPrimaryContainer = OnboardingTextPrimary,
    secondary = OnboardingTextSecondary,
    onSecondary = Color.White,
    secondaryContainer = OnboardingBadgeFill,
    onSecondaryContainer = OnboardingTextPrimary,
    background = OnboardingBackground,
    onBackground = OnboardingTextPrimary,
    surface = OnboardingBackground,
    onSurface = OnboardingTextPrimary,
    surfaceVariant = OnboardingPillTrack,
    onSurfaceVariant = OnboardingTextSecondary,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = OnboardingBackground,
    surfaceContainer = OnboardingCardFill,
    surfaceContainerHigh = OnboardingCardFill,
    surfaceContainerHighest = OnboardingPillTrack,
    outline = OnboardingCardBorder,
    outlineVariant = OnboardingDividerColor
)

@Composable
fun CameraPermissionOnboarding(
    showRationale: Boolean = false,
    permissionRequested: Boolean = false,
    cameraPermissionGranted: Boolean = false,
    storagePermissionGranted: Boolean = false,
    storageShowRationale: Boolean = false,
    storagePermissionRequested: Boolean = false,
    selectedStyle: UiStyle = UiStyle.GLASS,
    onSelectStyle: (UiStyle) -> Unit = {},
    onRequestPermission: () -> Unit,
    onRequestStoragePermission: () -> Unit = {},
    onOpenSettings: () -> Unit = {}
) {
    MaterialTheme(
        colorScheme = OnboardingLightColorScheme,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography
    ) {
        OnboardingContent(
            showRationale = showRationale,
            permissionRequested = permissionRequested,
            cameraPermissionGranted = cameraPermissionGranted,
            storagePermissionGranted = storagePermissionGranted,
            storageShowRationale = storageShowRationale,
            storagePermissionRequested = storagePermissionRequested,
            selectedStyle = selectedStyle,
            onSelectStyle = onSelectStyle,
            onRequestPermission = onRequestPermission,
            onRequestStoragePermission = onRequestStoragePermission,
            onOpenSettings = onOpenSettings
        )
    }
}

@Composable
private fun OnboardingContent(
    showRationale: Boolean,
    permissionRequested: Boolean,
    cameraPermissionGranted: Boolean,
    storagePermissionGranted: Boolean,
    storageShowRationale: Boolean,
    storagePermissionRequested: Boolean,
    selectedStyle: UiStyle,
    onSelectStyle: (UiStyle) -> Unit,
    onRequestPermission: () -> Unit,
    onRequestStoragePermission: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    // A permanent denial reports shouldShowRationale = false, exactly like a
    // never-asked install. Only treat it as permanent once a request actually ran.
    val cameraPermanentlyDenied =
        permissionRequested && !showRationale && !cameraPermissionGranted
    val storagePermanentlyDenied =
        storagePermissionRequested && !storageShowRationale && !storagePermissionGranted

    // Inspection mode (previews, deterministic screenshots) renders the settled
    // state immediately so capture timing cannot catch a half-faded frame.
    val inspection = LocalInspectionMode.current
    var revealed by remember { mutableStateOf(inspection) }
    LaunchedEffect(Unit) {
        if (!inspection) {
            delay(90.milliseconds)
            revealed = true
        }
    }

    val primaryLabelRes: Int
    val primaryAction: () -> Unit
    // Camera is required; storage is optional and requested only from its own
    // row, so the primary action never asks for both at once.
    if (cameraPermanentlyDenied) {
        primaryLabelRes = R.string.splash_open_settings
        primaryAction = onOpenSettings
    } else {
        primaryLabelRes = R.string.onboarding_allow_camera
        primaryAction = onRequestPermission
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = OnboardingBackground
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .displayCutoutPadding()
                .navigationBarsPadding()
        ) {
            // ── Scrollable body ───────────────────────────────────────────
            // A small screen or a large font scale grows the cards down the
            // page instead of clipping them; the action bar stays pinned.
            OnboardingReveal(
                visible = revealed,
                inspection = inspection,
                modifier = Modifier.weight(1f)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 20.dp, bottom = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .shadow(
                                    elevation = 3.dp,
                                    shape = CircleShape,
                                    clip = false,
                                    ambientColor = Color.Black.copy(alpha = 0.08f),
                                    spotColor = Color.Black.copy(alpha = 0.12f)
                                )
                                .clip(CircleShape)
                                .background(Color.White, CircleShape)
                                .border(1.dp, OnboardingCardBorder, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CameraAlt,
                                contentDescription = stringResource(R.string.retro_camera_icon_desc),
                                tint = OnboardingTextPrimary,
                                modifier = Modifier.size(34.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.splash_title),
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = Inter,
                            letterSpacing = 3.sp,
                            color = OnboardingTextPrimary,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.splash_tagline),
                            fontSize = 11.sp,
                            fontFamily = Inter,
                            letterSpacing = 4.sp,
                            color = OnboardingTextSecondary,
                            textAlign = TextAlign.Center
                        )
                    }

                    // ── Permissions ───────────────────────────────────────
                    OnboardingSectionHeader(
                        text = stringResource(R.string.onboarding_section_permissions)
                    )
                    OnboardingCard {
                        OnboardingPermissionRow(
                            icon = Icons.Rounded.CameraAlt,
                            title = stringResource(R.string.onboarding_camera_title),
                            subtitle = stringResource(R.string.onboarding_camera_desc),
                            granted = cameraPermissionGranted,
                            permanentlyDenied = cameraPermanentlyDenied,
                            pendingLabelRes = R.string.onboarding_status_required,
                            testTag = "camera_permission_row",
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (cameraPermanentlyDenied) onOpenSettings()
                                else onRequestPermission()
                            }
                        )
                        OnboardingDivider()
                        OnboardingPermissionRow(
                            icon = Icons.Rounded.PhotoLibrary,
                            title = stringResource(R.string.onboarding_storage_title),
                            subtitle = stringResource(R.string.onboarding_storage_desc),
                            granted = storagePermissionGranted,
                            permanentlyDenied = storagePermanentlyDenied,
                            pendingLabelRes = R.string.onboarding_status_optional,
                            testTag = "storage_permission_row",
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                if (storagePermanentlyDenied) onOpenSettings()
                                else onRequestStoragePermission()
                            }
                        )
                    }

                    // ── Appearance ────────────────────────────────────────
                    OnboardingSectionHeader(
                        text = stringResource(R.string.onboarding_section_appearance)
                    )
                    OnboardingCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = when (selectedStyle) {
                                    UiStyle.GLASS -> Icons.Rounded.BlurOn
                                    UiStyle.MATERIAL -> Icons.Rounded.AutoAwesome
                                },
                                contentDescription = null,
                                tint = OnboardingTextPrimary,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.ui_style_label),
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = OnboardingTextPrimary
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(selectedStyle.helperRes),
                                    fontSize = 13.sp,
                                    color = OnboardingTextSecondary
                                )
                            }
                        }
                        OnboardingSegmentedPill(
                            options = UiStyle.entries,
                            selected = selectedStyle,
                            onSelect = { style ->
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onSelectStyle(style)
                            },
                            itemTag = { style -> "ui_style_chip_${style.name}" }
                        ) { style, isSelected ->
                            Text(
                                text = stringResource(style.labelRes),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isSelected) OnboardingTextPrimary else OnboardingTextSecondary,
                                maxLines = 1
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                }
            }

            // ── Pinned action bar ─────────────────────────────────────────
            OnboardingReveal(visible = revealed, inspection = inspection) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Transparent,
                                0.35f to OnboardingBackground,
                                1f to OnboardingBackground
                            )
                        )
                        .padding(horizontal = 16.dp)
                        .padding(top = 12.dp, bottom = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .clip(OnboardingPillShape)
                            .background(OnboardingTextPrimary, OnboardingPillShape)
                            .clickable(role = Role.Button, onClick = primaryAction)
                            .testTag("enable_camera_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(primaryLabelRes),
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.5.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    if (showRationale) {
                        TextButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.testTag("open_settings_button")
                        ) {
                            Text(
                                text = stringResource(R.string.splash_open_settings),
                                color = OnboardingTextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}

// ── Building blocks ─────────────────────────────────────────────────────────

/**
 * Skips the entrance animation in inspection mode so previews and deterministic
 * screenshots always render the fully revealed page.
 */
@Composable
private fun OnboardingReveal(
    visible: Boolean,
    inspection: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    if (inspection) {
        Box(modifier = modifier) { content() }
    } else {
        AnimatedVisibility(
            visible = visible,
            modifier = modifier,
            enter = fadeIn(tween(260, easing = FastOutSlowInEasing)) +
                slideInVertically(tween(260, easing = FastOutSlowInEasing)) { it / 12 }
        ) {
            content()
        }
    }
}

private fun String.onboardingSentenceCase(): String =
    if (this == uppercase()) {
        lowercase().replaceFirstChar { it.titlecase() }
    } else {
        this
    }

@Composable
private fun OnboardingSectionHeader(text: String) {
    Text(
        text = text.onboardingSentenceCase(),
        color = OnboardingTextSecondary,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, top = 16.dp, bottom = 8.dp)
    )
}

@Composable
private fun OnboardingCard(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(
                elevation = 4.dp,
                shape = OnboardingCardShape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.08f),
                spotColor = Color.Black.copy(alpha = 0.12f)
            )
            .clip(OnboardingCardShape)
            .background(OnboardingCardFill, OnboardingCardShape)
            .border(1.dp, OnboardingCardBorder, OnboardingCardShape)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            content = { content() }
        )
    }
}

@Composable
private fun OnboardingDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(1.dp)
            .background(OnboardingDividerColor)
    )
}

/**
 * Icon badge shared by permission and info rows: a soft gray circle behind a
 * single ink glyph, the same weight as the Settings page's leading icons.
 */
@Composable
private fun OnboardingIconBadge(icon: ImageVector) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(OnboardingBadgeFill, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = OnboardingTextPrimary,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun OnboardingPermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    permanentlyDenied: Boolean,
    pendingLabelRes: Int,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !granted, onClick = onClick)
            .testTag(testTag)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OnboardingIconBadge(icon = icon)
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = OnboardingTextPrimary
            )
            Text(
                text = subtitle,
                fontSize = 13.sp,
                color = OnboardingTextSecondary
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        if (granted) {
            Surface(
                color = OnboardingTextPrimary,
                shape = OnboardingPillShape
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = stringResource(R.string.onboarding_status_granted),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1
                    )
                }
            }
        } else {
            Surface(
                color = OnboardingBadgeFill,
                shape = OnboardingPillShape
            ) {
                Text(
                    text = stringResource(
                        if (permanentlyDenied) R.string.onboarding_status_settings
                        else pendingLabelRes
                    ),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OnboardingTextPrimary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Frosted pill segmented control mirroring the Settings page's control: one
 * sliding white pill inside the gray track, no checkmarks.
 */
@Composable
private fun <T> OnboardingSegmentedPill(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    itemTag: (T) -> String,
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
                .height(58.dp)
                .clip(CircleShape)
                .background(OnboardingPillTrack, CircleShape)
                .border(1.dp, OnboardingCardBorder, CircleShape)
                .padding(6.dp)
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val itemWidth = maxWidth / options.size
                val selectedIndex = options.indexOf(selected).coerceAtLeast(0)
                val indicatorOffset by animateDpAsState(
                    targetValue = itemWidth * selectedIndex.toFloat(),
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    ),
                    label = "onboarding_pill_indicator"
                )
                Box(
                    modifier = Modifier
                        .offset { IntOffset(x = indicatorOffset.roundToPx(), y = 0) }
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
