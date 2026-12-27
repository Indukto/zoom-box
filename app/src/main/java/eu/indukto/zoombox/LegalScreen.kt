package eu.indukto.zoombox

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Privacy and open-source disclosures, styled as pages within the Settings surface. */
enum class LegalPage { Privacy, Licenses }

private val LegalBackground = Color(0xFFFAF9F9)
private val LegalCardFill = Color.White.copy(alpha = 0.90f)
private val LegalCardBorder = Color(0xFFD4D4D4).copy(alpha = 0.50f)
private val LegalDivider = Color(0xFFD4D4D4).copy(alpha = 0.40f)
private val LegalTextPrimary = Color(0xFF1E1E1E)
private val LegalTextSecondary = Color(0xFF525252)
private val LegalCardShape = RoundedCornerShape(24.dp)

private val LegalColorScheme = lightColorScheme(
    primary = LegalTextPrimary,
    onPrimary = Color.White,
    secondary = LegalTextSecondary,
    onSecondary = Color.White,
    background = LegalBackground,
    onBackground = LegalTextPrimary,
    surface = LegalBackground,
    onSurface = LegalTextPrimary,
    surfaceContainerLow = LegalBackground,
    outline = LegalCardBorder,
    outlineVariant = LegalDivider
)

@Composable
fun LegalScreen(page: LegalPage, onClose: () -> Unit) {
    BackHandler(onBack = onClose)

    MaterialTheme(
        colorScheme = LegalColorScheme,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography
    ) {
        LegalContent(page = page, onClose = onClose)
    }
}

@Composable
private fun LegalContent(page: LegalPage, onClose: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val titleRes = when (page) {
        LegalPage.Privacy -> R.string.privacy_title
        LegalPage.Licenses -> R.string.licenses_title
    }
    val sections = when (page) {
        LegalPage.Privacy -> listOf(
            Section(R.string.privacy_h_about, R.string.privacy_p_about),
            Section(R.string.privacy_h_photos, R.string.privacy_p_photos),
            Section(R.string.privacy_h_permissions, R.string.privacy_p_permissions),
            Section(R.string.privacy_h_backup, R.string.privacy_p_backup),
            Section(R.string.privacy_h_nodata, R.string.privacy_p_nodata),
            Section(R.string.privacy_h_children, R.string.privacy_p_children),
            Section(R.string.privacy_h_rights, R.string.privacy_p_rights)
        )
        LegalPage.Licenses -> listOf(
            Section(R.string.licenses_h_app, R.string.licenses_p_app),
            Section(R.string.licenses_h_libs, R.string.licenses_p_libs),
            Section(R.string.licenses_h_texts, R.string.licenses_p_texts)
        )
    }

    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val cutoutTop = WindowInsets.displayCutout.asPaddingValues().calculateTopPadding()
    val headerInset = maxOf(statusTop, cutoutTop)
    val headerHeight = 68.dp
    val headerFade = Brush.verticalGradient(
        0f to LegalBackground,
        0.42f to LegalBackground.copy(alpha = 0.94f),
        0.76f to LegalBackground.copy(alpha = 0.70f),
        1f to Color.Transparent
    )

    Surface(modifier = Modifier.fillMaxSize(), color = LegalBackground) {
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .testTag("legal_content"),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = headerInset + headerHeight + 4.dp,
                    bottom = 24.dp
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    LegalCard {
                        sections.forEachIndexed { index, section ->
                            if (index > 0) {
                                Spacer(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(1.dp)
                                        .padding(horizontal = 16.dp)
                                        .background(LegalDivider)
                                )
                            }
                            SectionBlock(section = section)
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(headerInset + 116.dp)
                    .background(headerFade)
            )

            // The same floating, frosted header used by Settings keeps these
            // disclosures visually connected to the screen that opened them.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .displayCutoutPadding()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BoxBackButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onClose()
                    }
                )
                Text(
                    text = stringResource(titleRes),
                    color = LegalTextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 50.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun BoxBackButton(onClick: () -> Unit) {
    Surface(
        modifier = Modifier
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
            .border(1.dp, LegalCardBorder, CircleShape)
            .clickable(onClick = onClick)
            .testTag("legal_back_button"),
        color = Color.Transparent,
        shape = CircleShape
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.close_settings_desc),
                tint = LegalTextPrimary,
                modifier = Modifier.size(27.dp)
            )
        }
    }
}

private data class Section(val headerRes: Int, val bodyRes: Int)

@Composable
private fun LegalCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(
                elevation = 4.dp,
                shape = LegalCardShape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.08f),
                spotColor = Color.Black.copy(alpha = 0.12f)
            )
            .border(1.dp, LegalCardBorder, LegalCardShape),
        color = LegalCardFill,
        shape = LegalCardShape
    ) {
        Column(content = { content() })
    }
}

@Composable
private fun SectionBlock(section: Section) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 16.dp)
    ) {
        Text(
            text = stringResource(section.headerRes),
            style = MaterialTheme.typography.titleSmall,
            color = LegalTextPrimary,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = stringResource(section.bodyRes),
            style = MaterialTheme.typography.bodyMedium,
            color = LegalTextSecondary,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}
