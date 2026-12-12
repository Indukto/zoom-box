package eu.indukto.zoombox

import androidx.activity.ComponentActivity
import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import android.content.Context
import android.graphics.Bitmap
import eu.indukto.zoombox.ui.theme.MyApplicationTheme
import eu.indukto.zoombox.ui.theme.UiStyle
import eu.indukto.zoombox.zoom.AspectRatio
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExampleRobolectricTest {

  @get:Rule
  val composeTestRule = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("ZoomBox Camera", appName)
  }

  @Test
  fun test_viewmodel_initial_states() {
    val viewModel = CameraViewModel(ApplicationProvider.getApplicationContext())
    assertFalse(viewModel.showGridLines.value)
    assertFalse(viewModel.showGalleryFrame.value)
    assertEquals(AspectRatio.RATIO_4_3, viewModel.aspectRatio.value)
  }

  @Test
  fun test_viewmodel_toggle_gallery_frame() {
    val viewModel = CameraViewModel(ApplicationProvider.getApplicationContext())
    // The film-card frame around gallery photos must default to OFF.
    assertFalse(viewModel.showGalleryFrame.value)
    viewModel.toggleGalleryFrame()
    assertTrue(viewModel.showGalleryFrame.value)
    viewModel.toggleGalleryFrame()
    assertFalse(viewModel.showGalleryFrame.value)
  }

  @Test
  fun test_bake_gallery_frame_enlarges_photo_with_cream_background() {
    val photo = Bitmap.createBitmap(360, 480, Bitmap.Config.ARGB_8888)
    val framed = bakeGalleryFrame(
      photo = photo,
      focalLength = 24,
      exposureTime = 1.0 / 1000.0,
      iso = 100
    )
    // The frame adds padding + a footer strip on both axes.
    assertTrue(framed.width > photo.width)
    assertTrue(framed.height > photo.height)
    // Top-left corner is the cream card background, not the photo.
    assertEquals(0xFFF9FAF9.toInt(), framed.getPixel(0, 0))
    photo.recycle()
    framed.recycle()
  }

  @Test
  fun test_viewmodel_toggle_grid_lines() {
    val viewModel = CameraViewModel(ApplicationProvider.getApplicationContext())
    assertFalse(viewModel.showGridLines.value)
    viewModel.toggleGridLines()
    assertTrue(viewModel.showGridLines.value)
    viewModel.toggleGridLines()
    assertFalse(viewModel.showGridLines.value)
  }

  @Test
  fun test_viewmodel_set_aspect_ratio() {
    val viewModel = CameraViewModel(ApplicationProvider.getApplicationContext())
    assertEquals(AspectRatio.RATIO_4_3, viewModel.aspectRatio.value)
    viewModel.setAspectRatio(AspectRatio.RATIO_1_1)
    assertEquals(AspectRatio.RATIO_1_1, viewModel.aspectRatio.value)
    viewModel.setAspectRatio(AspectRatio.RATIO_4_3)
    assertEquals(AspectRatio.RATIO_4_3, viewModel.aspectRatio.value)
  }

  @Test
  fun test_ui_settings_menu_interaction() {
    val viewModel = CameraViewModel(ApplicationProvider.getApplicationContext())

    // Grid toggle: the grid_overlay_button just calls toggleGridLines(), so
    // exercise the same state transition at the ViewModel level. The full
    // camera screen (CameraActiveScreen) can't be composed headlessly — it
    // hosts GL TextureView / CameraX surfaces that Robolectric can't provide.
    assertFalse(viewModel.showGridLines.value)
    viewModel.toggleGridLines()
    assertTrue(viewModel.showGridLines.value)

    // Settings screen is composable headlessly; verify the aspect-ratio chip
    // wiring flips the persisted state like the real click does. The initial
    // value is intentionally not assumed to be 4:3 — DataStore persists across
    // tests in this class, so the chip is chosen to differ from whatever the
    // async settings load settled on.
    composeTestRule.setContent {
      SettingsScreen(viewModel = viewModel, onClose = {})
    }

    val current = viewModel.aspectRatio.value
    val target = AspectRatio.entries.first { it != current }
    // On a phone-sized page the aspect chips can start below the fold. Scroll
    // the LazyColumn to the chip before clicking; a click on an off-screen node
    // lands on other chrome.
    val chipTag = "aspect_ratio_chip_${target.label}"
    composeTestRule.onNodeWithTag("settings_list").performScrollToNode(hasTestTag(chipTag))
    val aspectRatioItem = composeTestRule.onNodeWithTag(chipTag)
    aspectRatioItem.assertExists()
    aspectRatioItem.performClick()
    assertEquals(target, viewModel.aspectRatio.value)
  }

  @Test
  fun test_viewmodel_cycle_lens_is_noop_on_front_camera() {
    // Front camera has only one lens; cycling the bubble should not change
    // _selectedLensRole. Locks in the front-camera guard so a future
    // refactor can't silently re-introduce the "13/24/116 cycle on selfie
    // mode" bug.
    val viewModel = CameraViewModel(ApplicationProvider.getApplicationContext())
    viewModel.toggleCamera()
    assertTrue(viewModel.isFrontCamera.value)
    val before = viewModel.selectedLensRole.value
    viewModel.cycleLens()
    assertEquals(before, viewModel.selectedLensRole.value)
  }

  @Test
  fun test_onboarding_opens_settings_after_permanent_denial() {
    var requestSent = false
    var settingsOpened = false
    composeTestRule.setContent {
      MyApplicationTheme(darkTheme = true) {
        CameraPermissionOnboarding(
          showRationale = false,
          permissionRequested = true,
          onRequestPermission = { requestSent = true },
          onOpenSettings = { settingsOpened = true }
        )
      }
    }
    // The CTA is revealed after the staggered entrance (about 1.1 s).
    composeTestRule.waitUntil(5_000) {
      composeTestRule.onAllNodesWithTag("enable_camera_button")
        .fetchSemanticsNodes().isNotEmpty()
    }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("enable_camera_button").performClick()
    assertTrue("the CTA must open system settings", settingsOpened)
    assertFalse("the CTA must not send another ignored request", requestSent)
  }

  @Test
  fun test_ui_style_key_parsing_falls_back_to_glass() {
    // An absent, empty or unknown stored value must keep the shipped chrome;
    // only the exact enum name opts into the Material 3 surfaces.
    assertEquals(UiStyle.GLASS, UiStyle.fromKey(null))
    assertEquals(UiStyle.GLASS, UiStyle.fromKey(""))
    assertEquals(UiStyle.GLASS, UiStyle.fromKey("garbage"))
    assertEquals(UiStyle.MATERIAL, UiStyle.fromKey("MATERIAL"))
    // A choice saved before the rename must keep working.
    assertEquals(UiStyle.GLASS, UiStyle.fromKey("LIQUID_GLASS"))
    assertEquals(UiStyle.MATERIAL, UiStyle.fromKey("MATERIAL_EXPRESSIVE"))
  }

  // A normal phone frame: the setup page no longer scrolls, so the picker
  // must sit inside the viewport at this size.
  @Config(qualifiers = "w411dp-h891dp")
  @Test
  fun test_setup_style_picker_switches_style() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val selected = mutableStateOf(UiStyle.GLASS)
    composeTestRule.setContent {
      MyApplicationTheme(darkTheme = true) {
        CameraPermissionOnboarding(
          selectedStyle = selected.value,
          onSelectStyle = { selected.value = it },
          onRequestPermission = {},
          onOpenSettings = {}
        )
      }
    }
    // The picker reveals with the feature block after the entrance stagger.
    val tag = "ui_style_chip_MATERIAL"
    composeTestRule.waitUntil(5_000) {
      composeTestRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }
    composeTestRule.waitForIdle()
    // Both options carry their short name, so neither tile needs two lines.
    composeTestRule
      .onNodeWithText(app.getString(R.string.ui_style_glass))
      .assertExists()
    composeTestRule
      .onNodeWithText(app.getString(R.string.ui_style_material))
      .assertExists()
    composeTestRule.onNodeWithTag(tag).performClick()
    assertEquals(UiStyle.MATERIAL, selected.value)
    // A screen reader must hear which tile is active.
    composeTestRule.onNodeWithTag(tag).assertIsSelected()
    composeTestRule
      .onNodeWithTag("ui_style_chip_GLASS")
      .assertIsNotSelected()
    // The helper line names the style that is now active.
    composeTestRule
      .onNodeWithText(app.getString(R.string.ui_style_helper_material))
      .assertExists()
  }

  @Config(qualifiers = "w411dp-h891dp")
  @Test
  fun test_setup_style_tiles_grow_with_large_font() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val largeFont = Density(density = 2f, fontScale = 1.6f)
    composeTestRule.setContent {
      MyApplicationTheme(darkTheme = true) {
        CompositionLocalProvider(LocalDensity provides largeFont) {
          CameraPermissionOnboarding(
            selectedStyle = UiStyle.GLASS,
            onSelectStyle = {},
            onRequestPermission = {},
            onOpenSettings = {}
          )
        }
      }
    }
    val tag = "ui_style_chip_MATERIAL"
    composeTestRule.waitUntil(5_000) {
      composeTestRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }
    composeTestRule.waitForIdle()
    val tileHeight = composeTestRule.onNodeWithTag(tag).fetchSemanticsNode().size.height
    // The tile grows past the 88 dp minimum instead of clipping the name.
    val minHeight = with(largeFont) { 88.dp.toPx() }
    assertTrue(
      "tile must grow for a large font: tile=$tileHeight min=$minHeight",
      tileHeight > minHeight
    )
    val labelHeight = composeTestRule
      .onNodeWithText(app.getString(R.string.ui_style_material), useUnmergedTree = true)
      .fetchSemanticsNode().size.height
    val chromeHeight = with(largeFont) { (36 + 8 + 24).dp.toPx() }
    assertTrue(
      "label must fit inside the tile: tile=$tileHeight label=$labelHeight chrome=$chromeHeight",
      tileHeight >= labelHeight + chromeHeight
    )
  }
}

