package eu.indukto.zoombox

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.getSystemService

/**
 * Decides whether the front camera lights the subject with the screen
 * instead of the (absent) LED. `flashMode` uses CameraUi's int encoding:
 * 0 = auto, 1 = on, 2 = off.
 */
object ScreenFlashPolicy {
    /** Below this illuminance (lux) an auto front shot uses the screen. */
    const val AUTO_LUX_THRESHOLD = 30f

    /** No reading yet: treat as dark so the first front shot is not lost. */
    private const val UNKNOWN_LUX = 0f

    fun shouldUse(isFrontCamera: Boolean, flashMode: Int, ambientLux: Float?): Boolean {
        val lux = ambientLux ?: UNKNOWN_LUX
        return when (flashMode) {
            1 -> true
            0 -> isFrontCamera && lux < AUTO_LUX_THRESHOLD
            else -> false
        }
    }
}

/**
 * Ambient illuminance for the screen-flash auto decision.
 *
 * Reads are kept in a mutable state read only at capture time, so a sensor
 * tick does not recompose the camera screen. Listening stops while [enabled]
 * is false: the lit screen would otherwise bias the reading.
 */
@Composable
fun rememberAmbientLuxState(enabled: Boolean): State<Float?> {
    val lux = remember { mutableStateOf<Float?>(null) }
    val context = LocalContext.current
    DisposableEffect(enabled) {
        if (!enabled) return@DisposableEffect onDispose { }
        val manager = context.getSystemService<SensorManager>()
        val sensor = manager?.getDefaultSensor(Sensor.TYPE_LIGHT)
        if (manager == null || sensor == null) return@DisposableEffect onDispose { }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                lux.value = event.values.firstOrNull()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        onDispose { manager.unregisterListener(listener) }
    }
    return lux
}

/** Finds the hosting [Activity] through Compose's ContextWrapper chain. */
fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
