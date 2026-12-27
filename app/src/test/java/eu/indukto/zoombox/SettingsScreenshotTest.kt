package eu.indukto.zoombox

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.test.core.app.ApplicationProvider
import eu.indukto.zoombox.ui.theme.MyApplicationTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.github.takahirom.roborazzi.captureRoboImage
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsScreenshotTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
  private val createdFiles = mutableListOf<File>()

  @After
  fun tearDown() {
    storeScope.cancel()
    createdFiles.forEach { it.delete() }
  }

  @Test
  fun captureSettingsScreenDark() {
    val viewModel = cameraViewModelAtDefaults()
    composeTestRule.setContent {
      MyApplicationTheme(darkTheme = true) {
        SettingsScreen(viewModel = viewModel, onClose = {})
      }
    }
    settle(viewModel)
    composeTestRule.onRoot().captureRoboImage("src/test/roborazzi/settings_screen_dark.png")
  }

  @Test
  fun captureSettingsScreenLight() {
    val viewModel = cameraViewModelAtDefaults()
    composeTestRule.setContent {
      MyApplicationTheme(darkTheme = false) {
        SettingsScreen(viewModel = viewModel, onClose = {})
      }
    }
    settle(viewModel)
    composeTestRule.onRoot().captureRoboImage("src/test/roborazzi/settings_screen_light.png")
  }

  /**
   * A private store per test keeps the capture independent of whatever another
   * Robolectric class persisted in the shared camera_settings store, and lets
   * the reset Job finish instead of hanging on a store whose file belongs to
   * an earlier sandbox.
   */
  private fun cameraViewModelAtDefaults(): CameraViewModel {
    val app: Application = ApplicationProvider.getApplicationContext()
    val store: DataStore<Preferences> = PreferenceDataStoreFactory.create(
      scope = storeScope,
      produceFile = {
        File(app.cacheDir, "settings-shot-${System.nanoTime()}.preferences_pb")
          .also { createdFiles += it }
      }
    )
    return CameraViewModel(app, UserPreferencesRepository(app, store))
  }

  /**
   * Pins the page to the defaults before it is captured. The reset writes ten
   * keys in one coroutine, each DataStore edit resuming on the main looper, so
   * join the returned Job instead of racing it.
   */
  private fun settle(viewModel: CameraViewModel) {
    composeTestRule.waitForIdle()
    val resetJob = viewModel.resetSettingsToDefaults()
    val deadline = System.currentTimeMillis() + 5_000
    while (!resetJob.isCompleted && System.currentTimeMillis() < deadline) {
      shadowOf(Looper.getMainLooper()).idle()
      Thread.sleep(10)
    }
    assertTrue("reset writes did not finish", resetJob.isCompleted)
    composeTestRule.waitForIdle()
  }
}
