package eu.indukto.zoombox.ui.theme

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import eu.indukto.zoombox.R

/**
 * Chrome style for the camera controls.
 *
 * [GLASS] is the shipped treatment: a Haze blur of the live preview plus the
 * AGSL rim in `LiquidGlass.kt`. [MATERIAL] replaces both with flat tonal
 * Material 3 surfaces and expressive shapes, so the same controls read as a
 * Material app instead of a glass overlay.
 *
 * Persisted by enum name, so reordering the entries is safe; [fromKey]
 * compares names, not ordinals, and also reads the two names used before the
 * short-label rename, so an install that saved a choice keeps it.
 *
 * The label and helper resources live here so the first-run tiles and the
 * Settings row cannot name the same style two ways.
 */
enum class UiStyle(
    @StringRes val labelRes: Int,
    @StringRes val helperRes: Int
) {
    GLASS(R.string.ui_style_glass, R.string.ui_style_helper_glass),
    MATERIAL(R.string.ui_style_material, R.string.ui_style_helper_material);

    companion object {
        /** Names written by releases before the short-label rename. */
        private const val LEGACY_GLASS = "LIQUID_GLASS"
        private const val LEGACY_MATERIAL = "MATERIAL_EXPRESSIVE"

        /**
         * Parse a stored name. An absent or unknown value falls back to the
         * glass chrome, which is also what every pre-preference install and
         * every preview/test sees.
         */
        fun fromKey(key: String?): UiStyle {
            val name = key?.trim().orEmpty()
            return when {
                name.equals(GLASS.name, ignoreCase = true) ||
                    name.equals(LEGACY_GLASS, ignoreCase = true) -> GLASS
                name.equals(MATERIAL.name, ignoreCase = true) ||
                    name.equals(LEGACY_MATERIAL, ignoreCase = true) -> MATERIAL
                else -> GLASS
            }
        }
    }
}

/**
 * Read by every chrome surface. A composition local rather than a parameter
 * because the camera screen, the gallery viewer, the panels and the tutorial
 * draw chrome from leaves that have no ViewModel of their own.
 */
val LocalUiStyle = staticCompositionLocalOf { UiStyle.GLASS }

/**
 * Palette for the flat chrome. The film-chrome containers keep the white and
 * amber glyphs readable on the black viewfinder in both system themes, which a
 * dynamic (possibly light) scheme would not. One owner so the camera deck,
 * panels and gallery cannot drift apart.
 */
internal object UiChrome {
    /** Large flat card: one tonal step above the black viewfinder. */
    private val surface = FilmDarkColorScheme.surfaceContainerHigh

    /** Small control on a card or on the viewfinder: one step lighter than [surface]. */
    private val controlFill = FilmDarkColorScheme.surfaceContainerHighest

    /**
     * Hairline that gives a flat surface an edge. On black, a fill alone
     * disappears; the outline is what makes the button readable. The alpha is
     * set so the ring composites to at least 3:1 against both fills — see
     * `UiStylePreferenceTest`.
     */
    val outline = FilmDarkColorScheme.outline.copy(alpha = 0.8f)

    /** Ring for a selected surface: the amber accent at full strength. */
    val outlineActive = FilmDarkColorScheme.primary

    /** Fill for a large card, or the amber container when active. */
    fun container(active: Boolean = false) =
        if (active) FilmDarkColorScheme.primaryContainer else surface

    /** Fill for a small control, or the amber container when selected. */
    fun control(active: Boolean = false) =
        if (active) FilmDarkColorScheme.primaryContainer else controlFill

    val lowest = FilmDarkColorScheme.surfaceContainerLowest
}

/**
 * Flat Material chrome: tonal fill plus a hairline ring. The ring is what
 * keeps a control readable on black or on a same-tone card, so every flat
 * surface shares this one definition instead of restating the widths.
 */
internal fun Modifier.materialChrome(
    shape: Shape,
    fill: Color = UiChrome.control(),
    active: Boolean = false
): Modifier = this
    .clip(shape)
    .background(fill, shape)
    .border(
        width = if (active) 1.5.dp else 1.dp,
        color = if (active) UiChrome.outlineActive else UiChrome.outline,
        shape = shape
    )
