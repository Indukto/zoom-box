@file:Suppress(
    "unused",
    "UnusedImport",
    "UnusedImports",
    "RedundantQualifierName",
    "RemoveRedundantQualifierName",
    "missingPermission",
    "MissingPermission",
    "RedundantSuppression"
)

package eu.indukto.zoombox

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import androidx.camera.core.Camera
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import eu.indukto.zoombox.color.CubeLut
import eu.indukto.zoombox.color.LOOK_CROSSFADE_DURATION_MS
import eu.indukto.zoombox.color.LutPreviewView
import eu.indukto.zoombox.color.RetroRenderParams
import eu.indukto.zoombox.color.lerp
import eu.indukto.zoombox.zoom.CaptureExtension
import eu.indukto.zoombox.zoom.LensCatalog
import eu.indukto.zoombox.zoom.LensRole
import eu.indukto.zoombox.zoom.PreviewSessionManager
import eu.indukto.zoombox.zoom.ZoomBoxCalculator
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor

fun captureWithCamera2(
    context: Context,
    targetLogicalId: String,
    targetPhysicalId: String,
    targetFocalLength: Int,
    flashMode: Int,
    onCaptured: (File) -> Unit,
    onError: (Exception) -> Unit
) {
    val directory = context.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES) ?: context.cacheDir
    val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    val photoFile = uniqueCaptureFile(directory, "RETRO_IMG_${timeStamp}_${targetFocalLength}mm", ".jpg")

    val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val cameraThread = HandlerThread("Camera2Capture").apply { start() }
    val cameraHandler = Handler(cameraThread.looper)

    fun cleanup(reader: ImageReader? = null, device: CameraDevice? = null) {
        try { reader?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        cameraThread.quitSafely()
    }

    try {
        val characteristics = cameraManager.getCameraCharacteristics(targetLogicalId)

        val physicalChars = try {
            cameraManager.getCameraCharacteristics(targetPhysicalId)
        } catch (_: Exception) { characteristics }
        val sensorOrientation = physicalChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0

        val configMap = physicalChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val outputSizes = configMap?.getOutputSizes(ImageFormat.JPEG)
        val size = outputSizes?.maxByOrNull { it.width * it.height }
        if (size == null) { cleanup(); onError(RuntimeException("No JPEG output size")); return }

        val imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)

        val deviceRotation = when (context.displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val jpegOrientation = (sensorOrientation + deviceRotation) % 360

        cameraManager.openCamera(targetLogicalId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                try {
                    val sessionCallback = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                            requestBuilder.addTarget(imageReader.surface)
                            requestBuilder.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                            requestBuilder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                            when (flashMode) {
                                0 -> requestBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                                1 -> requestBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                                else -> {
                                    requestBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                                    requestBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                }
                            }
                            val request = requestBuilder.build()

                            imageReader.setOnImageAvailableListener({ reader ->
                                try {
                                    val image = reader.acquireLatestImage()
                                    if (image != null) {
                                        val buffer = image.planes[0].buffer
                                        val bytes = ByteArray(buffer.remaining())
                                        buffer.get(bytes)
                                        FileOutputStream(photoFile).use { it.write(bytes) }
                                        image.close()
                                    }
                                } catch (e: Exception) {
                                    Log.e("CameraPreviewView", "Error reading Camera2 image", e)
                                } finally {
                                    cleanup(imageReader, camera)
                                    onCaptured(photoFile)
                                }
                            }, cameraHandler)

                            session.capture(request, object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                                    Log.e("CameraPreviewView", "Camera2 capture failed: ${failure.reason}")
                                    cleanup(imageReader, camera)
                                    onError(RuntimeException("Capture failed"))
                                }
                            }, cameraHandler)
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            Log.e("CameraPreviewView", "Camera2 session configure failed")
                            cleanup(imageReader, camera)
                            onError(RuntimeException("Session configure failed"))
                        }
                    }

                        val outputConfig = OutputConfiguration(imageReader.surface)
                        outputConfig.setPhysicalCameraId(targetPhysicalId)
                        val executor = java.util.concurrent.Executor { command -> cameraHandler.post(command) }
                        val sessionConfig = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(outputConfig), executor, sessionCallback)
                        camera.createCaptureSession(sessionConfig)
                } catch (e: Exception) {
                    Log.e("CameraPreviewView", "Error creating Camera2 session", e)
                    cleanup(imageReader, camera)
                    onError(e)
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                Log.e("CameraPreviewView", "Camera2 disconnected")
                cleanup(imageReader, camera)
                onError(RuntimeException("Camera disconnected"))
            }

            override fun onError(camera: CameraDevice, error: Int) {
                Log.e("CameraPreviewView", "Camera2 error: $error")
                cleanup(imageReader, camera)
                onError(RuntimeException("Camera error: $error"))
            }
        }, cameraHandler)
    } catch (e: Exception) {
        Log.e("CameraPreviewView", "Error opening Camera2 device", e)
        cleanup()
        onError(e)
    }
}

@Composable
fun CameraPreviewView(
    modifier: Modifier = Modifier,
    selectedLensRole: LensRole = LensRole.PRIMARY,
    digitalZoomRatioFlow: StateFlow<Float>,
    exposure: Float,
    flashMode: Int,
    isFrontCamera: Boolean,
    activeExtension: CaptureExtension = CaptureExtension.NONE,
    isRawCapturing: Boolean = false,
    previewPaused: Boolean = false,
    zoomEnabled: Boolean = true,
    renderParams: RetroRenderParams = RetroRenderParams(),
    activeLut: CubeLut? = null,
    useFilteredPreview: Boolean = true,
    onZoomChanged: (Float) -> Unit,
    onZoomTick: () -> Unit = {},
    // Visual rubber-band overshoot in zoom-ratio units (0 when settled).
    // Written per gesture frame; the caller must sink it into a flow/state
    // that only the zoom-box overlay leaf collects, so the ~60fps writes
    // never recompose the wider screen. Capture always uses the clamped
    // onZoomChanged value.
    onZoomOvershoot: (Float) -> Unit = {},
    onAvailableFocalLengths: (List<Float>) -> Unit,
    imageCaptureProvider: (ImageCapture) -> Unit,
    onLensCatalogReady: ((LensCatalog.CatalogResult) -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val cameraProviderFuture = remember { ProcessCameraProvider.getInstance(context) }

    // Filtered looks use the OpenGL preview so their LUT/effects are rendered
    // live. A pass-through look (no LUT and no render stage — NORMAL, or any
    // bundled profile that grades nothing) deliberately uses CameraX's stock
    // PreviewView instead of the custom GL view: the latter owns an extra EGL
    // context whose buffer can be resized during the first edge-to-edge
    // Compose layout pass (the Pixel logcat shows that as a BLASTBufferQueue
    // size mismatch and an abandoned consumer). A look with no GPU effects to
    // justify that extra surface keeps it on the stable CameraX path, which
    // avoids the startup race entirely. Both views are TextureView-based
    // (in-window), which is also what lets the control bubble's backdrop blur
    // sample the video.
    //
    // The caller decides this from the registry (`CameraProfileRegistry
    // .isPassThrough`), so a JSON-only look routes the same way an enum one
    // does.
    // Bumped by LutPreviewView when it rebuilds its EGL chain after a dead
    // context. Part of the bind effect's keys below so the recovery re-runs
    // the proven unbindAll → bindToLifecycle path: a rebuilt GL chain mints a
    // fresh camera SurfaceTexture, and the rebind is what makes CameraX wrap
    // it — without the rebind the viewfinder would stay black forever.
    val glRecoveryTick = remember { mutableStateOf(0) }
    val lutPreviewView = remember {
        LutPreviewView(context).apply {
            onContextLost = { glRecoveryTick.value = glRecoveryTick.value + 1 }
        }
    }
    val normalPreviewView = remember {
        PreviewView(context).apply {
            // Force TextureView rather than PreviewView's default SurfaceView.
            // The affected Pixel logcat showed a SurfaceView BLAST buffer-size
            // mismatch during startup; compatible mode avoids that separate
            // SurfaceView buffer while preserving the normal camera preview.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    // ── GL view prewarm ──
    // A look switch only changes which view the camera feeds, never which use
    // cases are bound, so it hands the live Preview a different
    // SurfaceProvider instead of reopening the camera. CameraX still rebuilds
    // its capture session around the new surface and delivers nothing until
    // that finishes, so the GL chain itself — EGL context plus the large
    // grading shader — must not be built in that same window, or the gap grows
    // into a visible black screen.
    //
    // The GL view is therefore mounted just after the first edge-to-edge
    // layout pass — attaching it DURING that pass resized its TextureView
    // buffer under the EGL window surface, the BLAST size mismatch this route
    // split exists to avoid — and initializes behind the live stock preview,
    // where that cost is invisible. The first session deliberately stays on
    // the stock CameraX surface: opening the camera on GL before it has ever
    // streamed left the launch viewfinder black, so the swap happens on the
    // first graded look instead (covered by the still frame below).
    var glMounted by remember { mutableStateOf(false) }
    LaunchedEffect(lutPreviewView) {
        if (!glMounted) {
            delay(GL_MOUNT_DELAY_MS)
            glMounted = true
        }
    }
    val activeSurfaceProvider = if (useFilteredPreview) {
        lutPreviewView.surfaceProvider
    } else {
        normalPreviewView.surfaceProvider
    }

    // Last frame of the route being left, shown over the viewfinder until the
    // route being entered presents a frame of its own: the session rebuild
    // leaves the incoming surface blank, and a frozen scene reads far better
    // than a black screen.
    var routeCover by remember { mutableStateOf<ImageBitmap?>(null) }
    DisposableEffect(lutPreviewView) {
        lutPreviewView.onFirstFrame = { routeCover = null }
        onDispose { lutPreviewView.onFirstFrame = null }
    }
    // Safety net: the first-frame callback is best-effort (a context loss right
    // after the swap would skip it), so the still frame can never stay up.
    LaunchedEffect(routeCover) {
        if (routeCover != null) {
            delay(GL_COVER_TIMEOUT_MS)
            routeCover = null
        }
    }

    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setTargetRotation(context.displayRotation)
            .setFlashMode(ImageCapture.FLASH_MODE_AUTO)
            .build()
    }

    var camera by remember { mutableStateOf<Camera?>(null) }
    var activeImageCapture by remember { mutableStateOf(imageCapture) }
    // Which preview route (GL vs stock CameraX) the LIVE session is actually
    // feeding. null until the first bind. The route-swap effect below compares
    // it against `useFilteredPreview` so a look switch updates the surface
    // provider instead of re-opening the camera.
    var boundRouteFiltered by remember { mutableStateOf<Boolean?>(null) }

    // Cache the lens catalog across recompositions. LensCatalog.enumerate()
    // blocks while reading Camera2 characteristics for every camera on the
    // device (50-200ms on most phones) — running it inside the rebind
    // LaunchedEffect meant every lens tap paid that cost on the main
    // thread, contributing to the visible black-flash gap. We do the
    // enumeration exactly once here and stash the result in a holder so
    // the rebind path can read it synchronously without triggering the
    // SystemCamera stall again.
    val catalogHolder = remember { CatalogHolder() }

    // Hoist PreviewSessionManager to a `remember`-ed instance. Previous
    // versions constructed one inside the LaunchedEffect body, which meant
    // a fresh manager (and a nulled-out currentPreview / currentImageCapture
    // / currentLogicalCameraId) every time the effect re-keyed. That broke
    // the in-place-replace + recovery strategy entirely — the recovery
    // branch could never find `previousPreview` because each effect had a
    // brand-new manager. Keeping the instance alive across all composition
    // passes lets the bind path see the use cases we previously attached
    // and properly rollback / recover on failure.
    val previewManager = remember { PreviewSessionManager(context, lifecycleOwner) }

    LaunchedEffect(activeImageCapture) { imageCaptureProvider(activeImageCapture) }

    // ── Standby recovery: black viewfinder after screen-off / background ──
    // After standby the activity goes STOP → START and the app used to rely
    // entirely on CameraX's *implicit* camera reopen. That reopen fails
    // intermittently (same flaky-HAL family the manual bind path already
    // works around with unbindAll + retry delays), and nothing ever re-ran
    // the bind effect below — its keys (lens, front, extension, RAW,
    // preset, catalog) don't change across standby — so the viewfinder
    // stayed black until a lens switch forced a fresh bind. That is exactly
    // the reported symptom and its workaround.
    //
    // Fix: make the transition explicit. On STOP we proactively
    // PreviewSessionManager.release() (its own doc comment already names
    // lifecycle STOP as a caller — it just was never wired) and drop the
    // stale Camera handle so the zoom/exposure/flash effects stop driving a
    // closed camera. On the next START we bump resumeRebindTick, which is
    // part of the bind effect's keys, so resume performs the exact same
    // proven unbindAll → bindToLifecycle path (with MTK retry delays and
    // the recovery branch) as a lens switch.
    //
    // The sawStopSinceBind guard keeps cold start cheap: the first ON_START
    // arrives with no preceding STOP, so it no-ops instead of paying a
    // redundant unbindAll + rebind flash on every launch.
    var resumeRebindTick by remember { mutableStateOf(0) }
    var sawStopSinceBind by remember { mutableStateOf(false) }
    // Last provider instance seen by the bind effect. Used for the
    // non-blocking ON_STOP release below: cameraProviderFuture.get() would
    // block the main thread if the provider weren't ready yet, while this
    // ref is only ever non-null after a bind pass actually ran — i.e.
    // exactly when there can be something bound worth releasing.
    var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    sawStopSinceBind = true
                    camera = null
                    try {
                        boundProvider?.let { previewManager.release(it) }
                    } catch (_: Exception) {
                    }
                }
                Lifecycle.Event.ON_START -> {
                    if (sawStopSinceBind) {
                        sawStopSinceBind = false
                        resumeRebindTick++
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            try {
                lifecycleOwner.lifecycle.removeObserver(observer)
            } catch (_: Exception) {
            }
        }
    }

    // Defensive teardown: while CameraUi keeps CameraActiveScreen
    // perpetually mounted, the preview session itself is released whenever
    // a fullscreen opaque overlay covers it (previewPaused) or the activity
    // stops. If anything ever re-introduces a sibling-swap (a Navigation
    // compose graph, a quick-settings tab, a capture-review screen that
    // swaps CameraActiveScreen out), make sure
    // PreviewSessionManager.release() runs synchronously with the
    // composable's leave-composition event so we don't leave an orphaned
    // ProcessCameraProvider binding on the HAL — which is exactly what
    // produced the original bug's `evicting conflicting client` logcat.
    //
    // CameraX binds against the activity LifecycleOwner, so when the
    // activity is RESUMED (settings nav case) the implicit unbind is the
    //   weak/half-state path. Calling release() forces a real `unbindAll()`
    //   and clears our cached use cases, so the next remount sees the
    //   provider in a clean state.
    //
    // SCOPE EXPLANATION: onDispose runs when this composable LEAVES the
    // composition, not on every recomposition. While CameraUi keeps
    // CameraActiveScreen perpetually mounted, the only realistic leave
    // events are activity destruction or a future refactor that re-swaps
    // screens — both of which benefit from this explicit cleanup.
    DisposableEffect(Unit) {
        onDispose {
            try {
                val cp = cameraProviderFuture.get()
                previewManager.release(cp)
            } catch (e: Exception) {
                Log.w(
                    "CameraPreviewView",
                    "onDispose: previewManager.release failed (camera provider not yet available)",
                    e
                )
            }
        }
    }

    // Enumerate cameras once. The catalog result is also surfaced to the
    // ViewModel via onLensCatalogReady so it can drive the focal-bubble
    // row and the auto-correct-initial-lens logic.
    LaunchedEffect(Unit) {
        if (catalogHolder.value == null) {
            val result = withContext(Dispatchers.IO) {
                LensCatalog(context).enumerate()
            }
            catalogHolder.value = result
            onAvailableFocalLengths(result.allLenses.map { it.equivFocalMm }.sorted())
            onLensCatalogReady?.invoke(result)
        }
    }

    // Bind camera — re-keys on the inputs that actually require a new
    // CameraX session. We keep catalogHolder.value in the keys so a
    // rebind that fires BEFORE the enumeration completes will re-fire
    // once the catalog lands; otherwise the early `?: return@LaunchedEffect`
    // below would silently no-op the user's first lens tap. resumeRebindTick
    // is bumped by the standby lifecycle observer above so returning from
    // screen-off / background re-binds through this same path.
    // previewPaused releases the session while a fullscreen opaque overlay
    // (settings, photo viewer) covers the viewfinder and re-binds through
    // this same path when the overlay closes.
    //
    // `useFilteredPreview` is deliberately NOT a key: the look route only
    // changes which view camera frames are delivered to, and re-opening the
    // camera for it (unbindAll + MTK retry delays) blanked the viewfinder on
    // every pass-through ↔ graded switch. The route-swap effect below hands
    // the live Preview a new SurfaceProvider instead.
    LaunchedEffect(
        selectedLensRole,
        isFrontCamera,
        activeExtension,
        isRawCapturing,
        previewPaused,
        catalogHolder.value,
        resumeRebindTick,
        glRecoveryTick.value
    ) {
        // Never block the main thread on the provider future: at cold start
        // CameraX init (camera-service queries, disk I/O) can take hundreds
        // of ms to seconds, and LaunchedEffect runs on Main — a bare get()
        // here froze the whole UI (zoombox included) until init finished.
        // bindToLifecycle below still runs on Main per the CameraX contract.
        val cp = try {
            withContext(Dispatchers.IO) { cameraProviderFuture.get() }
        } catch (e: Exception) { null } ?: return@LaunchedEffect
        // Remember the provider for the non-blocking ON_STOP release (see
        // the standby observer above). Not part of the effect keys — it's
        // the process singleton, so this never triggers a restart loop.
        if (boundProvider !== cp) boundProvider = cp

        if (isRawCapturing || previewPaused) {
            // RELEASE the camera so RawCapture (Camera2) can take over
            // exclusively. Contention for the same camera device usually
            // leads to CAMERA_ERROR(3). Use PreviewSessionManager.release()
            // so it forgets its tracked use cases too — otherwise the
            // post-RAW recovery bind risks re-attaching stale use cases.
            // previewPaused reuses the same release: the live preview is
            // invisible behind a fullscreen opaque overlay, so keeping the
            // HAL stream + GL thread + TextureView uploads running only
            // burns GPU and stutters the overlay UI. Clearing the flag
            // re-keys this effect and re-binds through the normal path.
            previewManager.release(cp)
            camera = null
            return@LaunchedEffect
        }


        var didBind = false
        try {
            if (isFrontCamera) {
                val bound = previewManager.bindDefaultCamera(
                    cameraProvider = cp,
                    surfaceProvider = activeSurfaceProvider,
                    isFrontCamera = true,
                    flashMode = flashMode
                )
                camera = bound?.camera
                // Keep the capture the manager bound: the shutter calls
                // takePicture() on it, and an unbound instance cannot save.
                if (bound != null) activeImageCapture = bound.imageCapture
            } else {
                val catalog = catalogHolder.value ?: return@LaunchedEffect
                val targetProfile = when (selectedLensRole) {
                    LensRole.ULTRA_WIDE -> catalog.ultraWide
                    LensRole.PRIMARY -> catalog.primary
                    LensRole.TELE -> catalog.tele
                }

                val bound = if (targetProfile != null) {
                    previewManager.bindPreview(
                        cameraProvider = cp,
                        logicalCameraId = targetProfile.logicalCameraId,
                        physicalCameraId = targetProfile.physicalCameraId,
                        surfaceProvider = activeSurfaceProvider,
                        flashMode = flashMode,
                        extension = activeExtension
                    )
                } else null

                if (bound == null) {
                    // No LensProfile for the requested role, OR the bind
                    // failed and recovery didn't apply (see
                    // PreviewSessionManager). Fall back to
                    // DEFAULT_BACK_CAMERA so the viewfinder is never
                    // empty.
                    val fallback = previewManager.bindDefaultCamera(
                        cameraProvider = cp,
                        surfaceProvider = activeSurfaceProvider,
                        isFrontCamera = false,
                        flashMode = flashMode
                    )
                    camera = fallback?.camera
                    if (fallback != null) activeImageCapture = fallback.imageCapture
                } else {
                    camera = bound.camera
                    activeImageCapture = bound.imageCapture
                }
            }
            didBind = true
        } catch (e: CancellationException) {
            // A route change cancels this effect while CameraX is still
            // releasing the previous surface. Never turn that cancellation
            // into a successful-looking bind continuation.
            throw e
        } catch (e: Exception) {
            Log.e("CameraPreviewView", "Failed to bind camera lifecycle", e)
        }
        // `useFilteredPreview` here is the route this bind actually used, so a
        // route flip that landed while the bind was in flight is picked up by
        // the swap effect as a mismatch instead of being silently lost.
        if (didBind) boundRouteFiltered = useFilteredPreview
    }

    // ── Look route swap (fallback only) ──
    // With the session opened on the GL surface this never runs for an ordinary
    // look switch — the shader just renders the new look on the stream it
    // already has. It still has to run when the GL chain was not up in time
    // and the session opened on the stock surface: the live Preview then takes
    // the other provider and CameraX re-requests a surface on the session it
    // already has (a rebuild with no frames for ~0.5 s, which is why the
    // outgoing frame is held over the viewfinder until the new one presents).
    // Both providers defer that request until their own surface exists
    // (PreviewView natively, LutPreviewView via flushPendingSurfaceRequest),
    // so an early swap cannot leave the new view waiting on a request nobody
    // answers.
    LaunchedEffect(useFilteredPreview, camera) {
        camera ?: return@LaunchedEffect
        val bound = boundRouteFiltered ?: return@LaunchedEffect
        val wanted = useFilteredPreview
        if (bound == wanted) return@LaunchedEffect
        // The incoming surface has no picture until CameraX finishes the
        // rebuild, so hold the outgoing route's last frame over the viewfinder
        // for that window: a still of the scene reads as a stutter, black
        // reads as a broken camera.
        val outgoingFrame = if (wanted) {
            normalPreviewView.bitmap
        } else {
            lutPreviewView.bitmap
        }
        routeCover = try {
            outgoingFrame?.asImageBitmap()
        } catch (e: Exception) {
            Log.w("CameraPreviewView", "route cover capture failed", e)
            null
        }
        lutPreviewView.armFirstFrame()
        if (previewManager.switchSurfaceProvider(activeSurfaceProvider)) {
            boundRouteFiltered = wanted
        } else {
            // Nothing live to swap (the session is still coming up): restart
            // the bind path so the route can never stay on the wrong surface.
            lutPreviewView.disarmFirstFrame()
            routeCover = null
            resumeRebindTick++
        }
    }

    // Keep preview at 1.0x zoom
    LaunchedEffect(camera) {
        camera?.let { c ->
            try { c.cameraControl.setZoomRatio(1.0f) }
            catch (e: Exception) { Log.e("CameraPreviewView", "Error resetting zoom", e) }
        }
    }

    // Exposure is software-only: the slider grades through RetroRenderParams
    // (preview shader + CPU/GPU capture all read the same snapshot), never
    // through hardware AE compensation. Driving both stacked the labeled EV
    // twice on capture (once baked into the frame, once in applyRetroFilter)
    // and behaved differently per device — unsupported lenses and the RAW
    // Camera2 path only ever applied it once.

    LaunchedEffect(flashMode, camera, isFrontCamera, activeImageCapture) {
        // Still-photo flash only: never leave the torch (continuous LED) on.
        // FLASH_MODE_ON fires the LED at capture time; enableTorch(true)
        // would keep it lit like a flashlight the whole time mode ON is set.
        camera?.let { c -> try { c.cameraControl.enableTorch(false) } catch (e: Exception) {} }
        // The front camera has no LED. Its light comes from the screen flash,
        // and FLASH_MODE_ON on a flash-less camera can fail the capture.
        activeImageCapture.flashMode = if (isFrontCamera) {
            ImageCapture.FLASH_MODE_OFF
        } else {
            when (flashMode) {
                0 -> ImageCapture.FLASH_MODE_AUTO
                1 -> ImageCapture.FLASH_MODE_ON
                else -> ImageCapture.FLASH_MODE_OFF
            }
        }
    }

    // ── Look crossfade driver (~250 ms, interruptible) ──
    // The target snapshot is built by the caller from the same
    // CameraProfileRegistry the capture pipeline uses, so the live
    // viewfinder and the saved JPEG always agree — including for JSON look
    // profiles. Captures read the registry directly (final target values),
    // never these mid-fade interpolations.
    //
    // A look change animates every grade knob (RetroRenderParams.lerp) plus
    // a dual-LUT blend (outgoing → incoming) with a linear 250 ms tween,
    // pushed imperatively per frame so no recomposition happens mid-fade.
    // White-balance / exposure slider ticks skip the fade and snap through
    // (they fire every drag frame — fading them would lag the sliders);
    // a slider tick landing mid-fade simply retargets the fade base, which
    // converges as soon as the finger lifts. Restarting from the last
    // delivered frame (not the fade origin) is what keeps rapid
    // next-next-next look switches gliding instead of jumping.
    val lookCursor = remember { LookCrossfadeCursor() }
    val lastLookTarget = remember { LookTarget() }
    LaunchedEffect(renderParams, activeLut) {
        val lookChanged = lastLookTarget.params?.withoutUserAdjustments() !=
            renderParams.withoutUserAdjustments() ||
            lastLookTarget.lut !== activeLut
        lastLookTarget.params = renderParams
        lastLookTarget.lut = activeLut
        if (!lookChanged || lookCursor.params == null) {
            // Slider tick (same look) or very first delivery: snap.
            lookCursor.params = renderParams
            lookCursor.lutA = activeLut
            lookCursor.lutB = null
            lookCursor.mix = 0f
            lutPreviewView.setRenderParams(renderParams)
            lutPreviewView.setLut(activeLut)
            return@LaunchedEffect
        }
        val fromParams = lookCursor.params!!
        // The in-flight blend can't be collapsed back into one LUT, so
        // restart from its dominant side — at most half a blend step away
        // from the displayed frame, far subtler than a snap.
        val fromLut = if (lookCursor.mix >= 0.5f) lookCursor.lutB else lookCursor.lutA
        val progress = Animatable(0f)
        try {
            progress.animateTo(
                1f,
                tween(LOOK_CROSSFADE_DURATION_MS, easing = LinearEasing)
            ) {
                val t = value
                val p = fromParams.lerp(renderParams, t)
                lookCursor.params = p
                lookCursor.lutA = fromLut
                lookCursor.lutB = activeLut
                lookCursor.mix = t
                lutPreviewView.setRenderParams(p)
                lutPreviewView.setLutBlend(fromLut, activeLut, t)
            }
        } catch (e: CancellationException) {
            // Superseded by a newer look (or a slider tick): the cursor
            // already holds the last delivered frame, so the replacement
            // effect restarts exactly from what is on screen. Never
            // converts cancellation into a bind continuation.
            throw e
        }
    }

    // Mirror the front-camera preview horizontally to match the stock
    // PreviewView behavior (selfie mirror).
    LaunchedEffect(isFrontCamera) {
        lutPreviewView.setFlipH(isFrontCamera)
    }

    // Zoom gesture — the ratio is collected HERE (not by the caller) so
    // per-gesture StateFlow writes recompose only this preview wrapper, not
    // the whole camera screen. `rememberUpdatedState` keeps the gesture
    // coroutine reading the latest value without restarting pointerInput.
    val digitalZoomRatio by digitalZoomRatioFlow.collectAsState()
    val currentDigitalZoom by rememberUpdatedState(digitalZoomRatio)
    val currentOnZoomChanged by rememberUpdatedState(onZoomChanged)
    val currentOnZoomTick by rememberUpdatedState(onZoomTick)
    val currentOnZoomOvershoot by rememberUpdatedState(onZoomOvershoot)
    val currentZoomEnabled by rememberUpdatedState(zoomEnabled)

    // Both preview views live in the tree in z-order: the GL view is always
    // below, the stock CameraX PreviewView (only while pass-through is the
    // routed look) above it. A look switch therefore changes which view is
    // visible and which one owns the camera surface — it never mounts or
    // unmounts a view under a running camera, which is what made the switch
    // flash black.
    Box(
        modifier = modifier.fillMaxSize().pointerInput(zoomEnabled) {
            val heightPx = size.height.toFloat().coerceAtLeast(1f)
            awaitEachGesture {
                // Await the down BEFORE the zoomEnabled check — this body must
                // never return without having suspended. awaitEachGesture
                // calls awaitAllPointersUp() after the body returns, and that
                // is a no-op when no finger is down (foundation 1.11.4
                // ForEachGesture.kt), so a body returning before awaiting
                // anything loops with zero suspension: the UI thread spins in
                // place, the app freezes and the ANR watchdog kills it. That
                // is the freeze/crash on non-primary lenses, where zoomEnabled
                // stays false (digital zoom is primary-only) and this body
                // used to bail before awaitFirstDown. With the down awaited
                // first, the early return below is safe: the post-body
                // awaitAllPointersUp() then drains exactly this gesture.
                awaitFirstDown(requireUnconsumed = false)
                if (!currentZoomEnabled) return@awaitEachGesture
                // Seed from the current VM value so the gesture doesn't jump
                var runningZoom = currentDigitalZoom
                var lastTick = tickIndexOf(ZoomBoxCalculator.clampZoom(runningZoom))
                // Coalesce ViewModel writes: pointer events arrive faster than
                // the overlay spring can settle, and retargeting the spring +
                // rewriting StateFlow on every sub-pixel move keeps the UI at
                // a constant 60fps recompose. Deltas under EPS change the box
                // by <1px (d(boxScale)/d(zoom) = -1/zoom^2; 0.002 * ~400px VF
                // width ~= 0.8px), so holding them back is visually identical
                // while roughly halving StateFlow churn. The exact final value
                // is always flushed when the gesture ends below.
                //
                // Rubber-band: runningZoom tracks the RAW finger value (capped
                // far outside for float sanity). The committed value sent to
                // the ViewModel is hard-clamped (capture truth, focal label);
                // the visual overshoot (rubberBand − clamped) is reported
                // separately so the overlay leaf can stretch the box with a
                // spring and snap back on release — the box over-shrinks past
                // 5x and resists past 1x instead of hitting a wall.
                var lastSentZoom = ZoomBoxCalculator.clampZoom(runningZoom)
                currentOnZoomOvershoot(
                    ZoomBoxCalculator.rubberBand(runningZoom) - lastSentZoom
                )
                do {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val pointers = event.changes.filter { it.pressed }
                    if (pointers.isEmpty()) break

                    val newZoom = if (pointers.size >= 2) {
                        val pinchFactor = event.calculateZoom()
                        if (pinchFactor == 1.0f) null
                        else (runningZoom * pinchFactor).coerceIn(
                            ZoomBoxCalculator.MIN_ZOOM_RATIO - 1.5f,
                            ZoomBoxCalculator.MAX_ZOOM_RATIO + 1.5f
                        )
                    } else {
                        val dragPx = -event.calculatePan().y
                        if (dragPx == 0f) null
                        else {
                            val fractionalDrag = dragPx / heightPx
                            (runningZoom * kotlin.math.exp(fractionalDrag / 0.7f)).coerceIn(
                                ZoomBoxCalculator.MIN_ZOOM_RATIO - 1.5f,
                                ZoomBoxCalculator.MAX_ZOOM_RATIO + 1.5f
                            )
                        }
                    }

                    if (newZoom != null) {
                        runningZoom = newZoom
                        val committed = ZoomBoxCalculator.clampZoom(newZoom)
                        currentOnZoomOvershoot(
                            ZoomBoxCalculator.rubberBand(newZoom) - committed
                        )
                        if (kotlin.math.abs(committed - lastSentZoom) > 0.002f) {
                            lastSentZoom = committed
                            currentOnZoomChanged(committed)
                        }
                        val tick = tickIndexOf(committed)
                        if (tick != lastTick) {
                            lastTick = tick
                            currentOnZoomTick()
                        }
                    }
                } while (event.changes.any { it.pressed })
                // Flush the exact resting value so the committed zoom always
                // matches the gesture, even when the tail sat within EPS, and
                // release the overshoot so the overlay springs back to the
                // clamped box.
                val restingCommitted = ZoomBoxCalculator.clampZoom(runningZoom)
                if (restingCommitted != lastSentZoom) {
                    currentOnZoomChanged(restingCommitted)
                }
                currentOnZoomOvershoot(0f)
            }
            }
    ) {
        if (glMounted) {
            AndroidView(
                factory = { lutPreviewView },
                modifier = Modifier.fillMaxSize()
            )
        }
        // The stock CameraX surface is only mounted while it carries the
        // session (cold-start fallback); once GL owns the route it would just
        // be an idle extra TextureView.
        if (boundRouteFiltered != true) {
            AndroidView(
                factory = { normalPreviewView },
                modifier = Modifier.fillMaxSize()
            )
        }
        routeCover?.let { frame ->
            Image(
                bitmap = frame,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/**
 * Delay before the GL view is mounted. Long enough to be clear of the first
 * edge-to-edge layout pass, short enough that its chain is warm well before a
 * look can be tapped.
 */
private const val GL_MOUNT_DELAY_MS = 700L

/** Upper bound for holding the outgoing route's frame over a covered swap. */
private const val GL_COVER_TIMEOUT_MS = 1_200L

private fun tickIndexOf(zoom: Float): Int {
    if (zoom <= 0f) return 0
    return (kotlin.math.ln(zoom) / kotlin.math.ln(1.08f)).toInt()
}

/**
 * Last frame the look-crossfade driver actually delivered to the GL
 * renderer. Plain holder (not State) — updated imperatively per animation
 * frame so mid-fade writes never schedule recompositions.
 */
private class LookCrossfadeCursor(
    var params: RetroRenderParams? = null,
    var lutA: CubeLut? = null,
    var lutB: CubeLut? = null,
    var mix: Float = 0f
)

/** Latest look target seen by the crossfade driver, for change detection. */
private class LookTarget(
    var params: RetroRenderParams? = null,
    var lut: CubeLut? = null
)

/**
 * The look-defining half of a render snapshot: everything except the user's
 * live white-balance / exposure adjustments. The crossfade driver compares
 * this (plus LUT identity) to tell a look switch — which fades — apart from
 * a slider tick — which snaps through immediately.
 */
private fun RetroRenderParams.withoutUserAdjustments(): RetroRenderParams =
    copy(temperature = 0f, tint = 0f, exposure = 0f)

/**
 * Small Compose-aware holder for the cached LensCatalog result. The value must
 * be observable: the initial bind effect can run before camera enumeration
 * finishes, and updating this holder must re-run that effect. LUT-backed
 * presets happen to trigger another recomposition when their LUT finishes
 * loading; NORMAL returns null, so a plain mutable field would leave NORMAL
 * permanently unbound with a black viewfinder.
 */
private class CatalogHolder {
    var value: LensCatalog.CatalogResult? by mutableStateOf(null)
}

fun triggerImageCapture(
    context: Context,
    imageCapture: ImageCapture,
    executor: Executor,
    targetRotation: Int,
    onCaptured: (File) -> Unit,
    onCaptureError: (ImageCaptureException) -> Unit
) {
    val directory = context.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES) ?: context.cacheDir
    val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    val photoFile = uniqueCaptureFile(directory, "RETRO_IMG_$timeStamp", ".jpg")
    // The ImageCapture's target rotation was set at bind time (possibly long
    // ago), so refresh it to the CURRENT physical rotation right before
    // capturing. The rotation comes from an OrientationEventListener (the
    // activity is locked to portrait, where Display.getRotation() keeps
    // reporting ROTATION_0) — this is what makes a photo taken with the
    // phone held sideways come out landscape instead of always portrait.
    // CameraX handles the sensor-side rotation math itself once the target
    // rotation is correct.
    imageCapture.targetRotation = targetRotation
    val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile).build()
    imageCapture.takePicture(outputOptions, executor,
        object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) { onCaptured(photoFile) }
            override fun onError(exception: ImageCaptureException) { onCaptureError(exception) }
        })
}

/**
 * First free `<stem>[ _n].suffix` in [directory]. Millis timestamps still
 * collide on rapid double-taps; the suffix loop makes overwrites impossible.
 */
private fun uniqueCaptureFile(directory: File, stem: String, suffix: String): File {
    var candidate = File(directory, stem + suffix)
    var n = 2
    while (candidate.exists()) {
        candidate = File(directory, stem + "_$n$suffix")
        n++
    }
    return candidate
}

/**
 * Returns the current display rotation in surface-rotation constants.
 *
 * `WindowManager.getDefaultDisplay()` was deprecated in API 30 in favour of
 * the per-Context `Display` (`Context.getDisplay()`); we use the modern
 * accessor where available and fall back to the deprecated one on older
 * devices (project minSdk is 29). The fallback warning is scoped to the
 * `else` branch and suppressed so it does not surface in the build log.
 */
private val Context.displayRotation: Int
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        display.rotation
    } else {
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
    }
