@file:Suppress(
    "unused",
    "UnusedImport",
    "UnusedImports",
    "ExifInterface",
    "RedundantQualifierName",
    "RemoveRedundantQualifierName",
    "RedundantSuppression"
)

package eu.indukto.zoombox

import android.app.Application
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.MediaActionSound
import android.media.ExifInterface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import eu.indukto.zoombox.color.CubeLut
import eu.indukto.zoombox.color.CubeLutParser
import eu.indukto.zoombox.color.CameraProfileRegistry
import eu.indukto.zoombox.color.GpuCaptureProcessor
import eu.indukto.zoombox.color.RetroRenderParams
import eu.indukto.zoombox.color.applyRetroFilter
import eu.indukto.zoombox.color.DoubleExposure
import eu.indukto.zoombox.color.LookEntry
import eu.indukto.zoombox.color.LookDraft
import eu.indukto.zoombox.color.LookDraftValidator
import eu.indukto.zoombox.color.CameraProfile
import eu.indukto.zoombox.color.UserLookStore
import eu.indukto.zoombox.color.UserLutStore
import eu.indukto.zoombox.color.profileId
import eu.indukto.zoombox.ui.theme.UiStyle
// The former standalone LutColorFilter class was removed when its trilinear
// blend got inlined into applyRetroFilter's parallel chunks (one pixel pass total).
import eu.indukto.zoombox.zoom.AspectRatio
import eu.indukto.zoombox.zoom.CaptureExtension
import eu.indukto.zoombox.zoom.CropRectCalculator
import eu.indukto.zoombox.zoom.FovMapper
import eu.indukto.zoombox.zoom.LensCatalog
import eu.indukto.zoombox.zoom.LensRole
import eu.indukto.zoombox.zoom.PreviewSessionManager
import eu.indukto.zoombox.zoom.RawCapture
import eu.indukto.zoombox.zoom.ZoomBoxCalculator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import java.io.File
import java.io.FileOutputStream
import kotlin.time.Duration.Companion.milliseconds

class CameraViewModel @JvmOverloads constructor(
    application: Application,
    // Injectable so a JVM test can drive a private DataStore instead of the
    // process-wide delegate that every Robolectric class shares. @JvmOverloads
    // keeps the (Application) constructor that AndroidViewModelFactory reflects
    // on for viewModel() / MainActivity; a plain default argument would erase it
    // and crash the app at startup.
    private val prefsRepo: UserPreferencesRepository = UserPreferencesRepository(application)
) : AndroidViewModel(application) {

    // All gallery / MediaStore file mechanics (scan, save, delete, EXIF)
    // live in PhotoStore; the ViewModel keeps only the state-flow
    // choreography around them.
    private val photoStore = PhotoStore(application)

    // One GPU still processor for the ViewModel's lifetime: its EGL display /
    // context are created once and reused across captures on a dedicated
    // thread (see GpuCaptureProcessor), instead of paying EGL setup per shot.
    private val gpuCaptureProcessor = GpuCaptureProcessor()

    // Post-processing is serialised, and in-flight count is a counter rather
    // than a boolean, because the shutter deliberately re-enables as soon as
    // the hardware hands back the file (`endCapture()` on the first line of
    // `processAndSavePhoto`). That makes rapid captures overlap by design: the
    // user can fire the next shot while the previous shot is still decoding,
    // grading and encoding.
    //
    // Two consequences, both of which were real bugs:
    //
    //  1. `_isCapturing` was a plain boolean, so the FIRST capture to finish
    //     cleared it for every capture still running. `listPhotos` reads it as
    //     `skipOrphanCleanup`, and with it wrongly false the orphan pass in
    //     PhotoStore would delete the working copy of a capture that was still
    //     in the middle of its own rename → MediaStore.insert window.
    //  2. Each overlapping pass peaks at several hundred MB (decode buffer +
    //     the GPU still processor's six full-frame buffers), so a burst of
    //     taps could exhaust the heap and the driver's readback staging —
    //     which is what produced the speckled "photos" reported from
    //     continuous shooting. The Mutex keeps exactly one pass in flight,
    //     so the peak stays at one capture's worth no matter how fast the
    //     user taps. Queued shots still save, just one after another.
    private val capturePipelineLock = Mutex()
    private val capturesInFlight = AtomicInteger(0)

    private companion object {
        /**
         * When true, captures try the GPU still pipeline
         * ([GpuCaptureProcessor]) first and fall back to the CPU filter on
         * any EGL/shader failure. Enabled by default with automatic CPU
         * fallback; the known caveat is that GPU grain (hash noise) and CPU
         * grain (value noise) still differ slightly — see DAZZ_PORT_ROUND2.md
         * — so a golden-image parity pass is the remaining work before this
         * path is considered byte-stable against the CPU result.
         */
        const val USE_GPU_CAPTURE = true

        /** Cap for delete-undo staging: bigger files delete without undo. */
        const val MAX_UNDO_BYTES = 25 * 1024 * 1024

        /** Parsed-LUT cache bound: 12 bundled LUTs fit, older user imports age out. */
        const val MAX_CACHED_LUTS = 12

        /**
         * Heap budget divisor for the decoded capture frame: at peak the CPU
         * filter holds two full-frame IntArrays (`pixels` plus the
         * soft-focus/fringing snapshot = 8 bytes per decoded pixel), and the
         * decoded/rotated/cropped Bitmaps sit alongside them. Capping the
         * decoded frame at maxMemory / 32 pixels keeps the arrays near a
         * quarter of the Java heap and leaves headroom for Bitmaps, Compose
         * and other allocations.
         */
        const val DECODE_HEAP_DIVISOR = 32L

        /** Floor for the memory-driven decode cap so tiny heaps still save a photo. */
        const val MIN_DECODE_PIXELS = 1_000_000L

        /** Downscaled retries after an OutOfMemoryError while grading. */
        const val MAX_GRADE_OOM_RETRIES = 2

        /** Stop halving the working frame once its short edge is this small. */
        const val MIN_GRADE_RETRY_EDGE_PX = 480
    }

    private val _selectedLensRole = MutableStateFlow(LensRole.PRIMARY)
    val selectedLensRole: StateFlow<LensRole> = _selectedLensRole.asStateFlow()

    // User-facing JPEG resolution preference (0.8 MP digicam / 3 MP / full).
    // gradeAndSavePhoto starts from `_outputResolution.value.inSampleSize`
    // and passes it to the decoder — the full-decode BitmapFactory branch via
    // Options.inSampleSize, and the crop-region BitmapRegionDecoder branch via
    // the Options object given to decodeRegion. It raises the sample size
    // further when the decoded frame would not fit the available heap.
    private val _outputResolution = MutableStateFlow(OutputResolution.THREE_MEGAPIXEL)
    val outputResolution: StateFlow<OutputResolution> = _outputResolution.asStateFlow()

    // ── Film-style picker scroll position ─────────────────────────────────
    // Cached snapshot of the LazyListState's first-visible cell, exposed to
    // the UI so `rememberLazyListState(...)` can seed its initial scroll on
    // open. These mirror the DataStore copy but live in memory so the
    // first composition can read them without an async hop.

    private val _filmStyleScrollIndex = MutableStateFlow(0)
    val filmStyleScrollIndex: StateFlow<Int> = _filmStyleScrollIndex.asStateFlow()

    private val _filmStyleScrollOffset = MutableStateFlow(0)
    val filmStyleScrollOffset: StateFlow<Int> = _filmStyleScrollOffset.asStateFlow()

    private val _previewLensRole = MutableStateFlow(LensRole.PRIMARY)

    private val _captureLensRole = MutableStateFlow(LensRole.PRIMARY)

    private val _digitalZoomRatio = MutableStateFlow(1.0f)
    val digitalZoomRatio: StateFlow<Float> = _digitalZoomRatio.asStateFlow()

    private val _effectiveFocalLength = MutableStateFlow(24)
    val effectiveFocalLength: StateFlow<Int> = _effectiveFocalLength.asStateFlow()

    private val _boxScale = MutableStateFlow(1f)
    val boxScale: StateFlow<Float> = _boxScale.asStateFlow()

    private val _availableFocalLengths = MutableStateFlow<List<Float>>(listOf(24f, 77f))

    var lensCatalogResult: LensCatalog.CatalogResult? = null
        private set

    // False until the first enumeration lands. The lens bubble gates its tap
    // on this (not on lensCatalogResult directly, which is a plain var and
    // would never recompose) so taps during slow CameraX init don't buzz
    // with no effect. cycleLens() no-ops on a null catalog either way.
    private val _lensCatalogReady = MutableStateFlow(false)
    val lensCatalogReady: StateFlow<Boolean> = _lensCatalogReady.asStateFlow()

    // Warmed in init (see the ProcessCameraProvider warm-up block) and read
    // in [cameraProviderForBind]. Nullable because init can lose the race on
    // very slow devices — the bind path falls back to fetching the future
    // itself in that case.
    @Volatile
    var cameraProviderWarmupFuture: androidx.camera.lifecycle.ProcessCameraProvider? = null
        private set

    /**
     * The pre-warmed [ProcessCameraProvider] for the preview bind, or null
     * when warm-up hasn't finished (or failed). The bind path treats null as
     * "fetch the future yourself" — identical behavior to before, just
     * without losing the warm-up's head start.
     */
    fun cameraProviderForBind(): androidx.camera.lifecycle.ProcessCameraProvider? =
        cameraProviderWarmupFuture

    private val _exposure = MutableStateFlow(0f)
    val exposure: StateFlow<Float> = _exposure.asStateFlow()

    private val _temperature = MutableStateFlow(0f)
    val temperature: StateFlow<Float> = _temperature.asStateFlow()

    private val _tint = MutableStateFlow(0f)
    val tint: StateFlow<Float> = _tint.asStateFlow()

    // Start in the pass-through route while persisted settings are loading.
    // The preview binds immediately in this stable CameraX route (cold-start
    // win: the viewfinder is live before DataStore answers); when a graded
    // persisted look arrives, useFilteredPreview flips and the session
    // rebinds to the GL surface — the same in-place rebind the app already
    // performs whenever the user switches to/from a pass-through look.
    // Keyed by look id (not FilmPreset) so JSON-only looks are selectable
    // too; FilmPreset.NORMAL's id is the pass-through default.
    private val _activeLookId = MutableStateFlow(FilmPreset.NORMAL.profileId)
    val activeLookId: StateFlow<String> = _activeLookId.asStateFlow()

    // Every selectable look. Seeded synchronously from the enum (no asset I/O,
    // so the picker can never render an empty grid) and replaced with the
    // registry catalog once the IO warm-up below has scanned `assets/cameras/`
    // — that pass is what adds JSON-only looks and any parameter tweaks.
    private val _lookCatalog = MutableStateFlow(CameraProfileRegistry.enumEntries())
    val lookCatalog: StateFlow<List<LookEntry>> = _lookCatalog.asStateFlow()

    // The look currently open in the editor, or null when the editor is shut.
    // This is the single source of truth for "is the editor open?": the editor
    // deck renders while it is non-null, and the viewfinder grades it instead
    // of the active look (see `previewRenderParams`). Nothing is written to
    // disk until the draft is saved, so a cancelled edit cannot leak into the
    // picker or a capture.
    private val _lookDraft = MutableStateFlow<LookDraft?>(null)
    val lookDraft: StateFlow<LookDraft?> = _lookDraft.asStateFlow()

    /**
     * Display name for [lookId], for the swipe toast. Unknown ids fall back
     * to the pass-through look's name rather than rendering an empty label.
     */
    fun lookDisplayName(lookId: String): String =
        cameraProfileRegistry.entryFor(lookId)?.displayName ?: FilmPreset.NORMAL.displayName

    // Flips true once persisted settings have been applied. No longer gates
    // the preview surface (the viewfinder binds immediately so cold start is
    // sub-second); kept as a diagnostic + test seam.
    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    // ── Physical device rotation (sensor-tracked) ─────────────────────────
    // The activity is locked to portrait, so Display.getRotation() keeps
    // reporting ROTATION_0 even when the phone is physically held sideways.
    // CameraX's docs prescribe an OrientationEventListener for exactly this
    // case: it tracks the sensor-derived device orientation so the capture
    // target rotation can follow how the phone is actually held — that's
    // what makes a photo taken in landscape come out landscape.
    private val _physicalRotation = MutableStateFlow(Surface.ROTATION_0)
    val physicalRotation: StateFlow<Int> = _physicalRotation.asStateFlow()

    private var orientationListener: OrientationEventListener? = null

    // Lazily-parsed LUTs keyed by asset path. Parsed once on first use and
    // reused for every subsequent capture that selects the same film.
    // Bounded LRU so a long session importing many user LUTs cannot pin
    // every parsed cube forever; synchronized because preview (main) and
    // capture (IO) ask concurrently.
    private val cachedLuts: MutableMap<String, CubeLut> =
        java.util.Collections.synchronizedMap(object : LinkedHashMap<String, CubeLut>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CubeLut>?): Boolean {
                return size > MAX_CACHED_LUTS
            }
        })


    // Backend look profiles (assets/cameras/*.json). JSON wins over the
    // in-code FilmPreset adapter when a matching id exists, so adding a look
    // no longer requires an enum edit. Loaded lazily on the capture thread.
    // User-authored looks live beside the bundled ones with the same JSON
    // schema, in their own directory. Owned by the ViewModel (not the registry)
    // because this is what saves, renames and deletes them.
    private val userLookStore by lazy {
        UserLookStore(UserLookStore.defaultDir(getApplication<Application>()))
    }

    private val cameraProfileRegistry by lazy {
        CameraProfileRegistry(getApplication<Application>(), userLookStore)
    }

    private val _flashMode = MutableStateFlow(0)
    val flashMode: StateFlow<Int> = _flashMode.asStateFlow()

    private val _isFrontCamera = MutableStateFlow(false)
    val isFrontCamera: StateFlow<Boolean> = _isFrontCamera.asStateFlow()

    private val _capturedPhotos = MutableStateFlow<List<File>>(emptyList())
    val capturedPhotos: StateFlow<List<File>> = _capturedPhotos.asStateFlow()

    private val _selectedPhoto = MutableStateFlow<File?>(null)
    val selectedPhoto: StateFlow<File?> = _selectedPhoto.asStateFlow()

    private val _showTemperatureSlider = MutableStateFlow(false)
    val showTemperatureSlider: StateFlow<Boolean> = _showTemperatureSlider.asStateFlow()

    private val _showExposureSlider = MutableStateFlow(false)
    val showExposureSlider: StateFlow<Boolean> = _showExposureSlider.asStateFlow()

    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    // ── Shutter-press state (decoupled from post-processing) ─────────────
    // `_isCapturing` flips true at the start of `processAndSavePhoto`, which
    // means it stays high for the entire bitmap-decode → EXIF → crop → LUT →
    // JPEG-encode → save pipeline (~0.5–3 s on a Pixel). Driving the shutter
    // button's visual scale off `_isCapturing` makes it look stuck-down for
    // the whole pipeline ("press feels heavy"), which is exactly what the
    // user reported. `_captureInFlight` is the narrower signal: it goes true
    // when the capture is fired and false the moment the camera hardware
    // hands back the image (BEFORE `processAndSavePhoto` even starts its
    // background work). The shutter scale + click-debounce both read this,
    // so the button visually snaps back the instant the picture is taken
    // and the user can fire the next shot immediately. `_isCapturing` stays
    // as an internal "post-processing busy" signal used by anything that
    // needs to gate on the entire pipeline (e.g. concurrent probes).
    private val _captureInFlight = MutableStateFlow(false)
    val captureInFlight: StateFlow<Boolean> = _captureInFlight.asStateFlow()

    /**
     * Mark the start of a capture. Call this from the UI the moment the
     * user clicks the shutter (just before the camera hardware is asked
     * to expose) so the button visual flips to its pressed state without
     * waiting on a recomposition round-trip through the view-model.
     *
     * Self-timer mode is the one exception — the click here starts a
     * countdown, not a capture, so the caller is expected to invoke
     * `beginCapture()` immediately before the real capture fires, not
     * at click time (keeps the shutter from being un-clickable during
     * the visible countdown).
     */
    fun beginCapture() { _captureInFlight.value = true }

    /**
     * Mark the end of a capture. Called inside the post-capture
     * callbacks (onImageSaved for the JPEG path, `onCaptured` / `onError`
     * for the Camera2 RAW path). Resetting synchronously inside the
     * callback — not deferred to the post-processing pipeline — is
     * what guarantees the shutter visually releases before the bitmap
     * decode / LUT apply / JPEG encode / MediaStore save runs.
     */
    fun endCapture() { _captureInFlight.value = false }

    /**
     * Claim one unit of post-processing work. A counter rather than a boolean
     * because post-processing deliberately outlives [captureInFlight]: the
     * shutter frees the instant the hardware delivers the file, so several
     * captures can be queued or running at once and a boolean would let the
     * first one to finish clear the flag for all the others. [listPhotos] and
     * the MediaStore observer read `_isCapturing` as `skipOrphanCleanup`, so a
     * premature false let the orphan pass delete a capture that was still
     * between its rename and its MediaStore row.
     */
    private fun beginPostProcessing() {
        capturesInFlight.incrementAndGet()
        _isCapturing.value = true
    }

    /** Release one unit claimed by [beginPostProcessing]. */
    private fun endPostProcessing() {
        _isCapturing.value = capturesInFlight.decrementAndGet() > 0
    }

    private val _lensSwitchTrigger = MutableStateFlow(0)

    private val _gridMode = MutableStateFlow(GridMode.THIRDS)
    val gridMode: StateFlow<GridMode> = _gridMode.asStateFlow()

    private val _gridLinesVisible = MutableStateFlow(true)
    val gridLinesVisible: StateFlow<Boolean> = _gridLinesVisible.asStateFlow()

    // Whether the shutter plays the system camera click. Defaults on so the
    // camera feels like the hardware shutter out of the box; the Settings page
    // can silence it without touching the device's system sound settings.
    private val _shutterSoundEnabled = MutableStateFlow(true)
    val shutterSoundEnabled: StateFlow<Boolean> = _shutterSoundEnabled.asStateFlow()

    // Whether the in-app gallery wraps each photo in the white film-card
    // frame (phone name + EXIF strip). Defaults to off; the user opts in
    // from the Settings page.
    private val _showGalleryFrame = MutableStateFlow(false)
    val showGalleryFrame: StateFlow<Boolean> = _showGalleryFrame.asStateFlow()

    // Chrome style for the camera controls (glass blur + rim vs flat tonal
    // Material 3 surfaces). Defaults to the shipped glass; the Settings page
    // switches it and the change applies on the next recomposition.
    private val _uiStyle = MutableStateFlow(UiStyle.GLASS)
    val uiStyle: StateFlow<UiStyle> = _uiStyle.asStateFlow()

    private val _aspectRatio = MutableStateFlow(AspectRatio.RATIO_4_3)
    val aspectRatio: StateFlow<AspectRatio> = _aspectRatio.asStateFlow()

    // 0 = Off, 3 = 3 s, 10 = 10 s
    private val _selfTimerMode = MutableStateFlow(0)
    val selfTimerMode: StateFlow<Int> = _selfTimerMode.asStateFlow()

    private val _doubleExposureActive = MutableStateFlow(false)
    val doubleExposureActive: StateFlow<Boolean> = _doubleExposureActive.asStateFlow()

    // The retained "previous exposure" the next shot composites onto, plus
    // whether one exists yet (the Settings subtitle says so instead of the
    // user wondering why enabling it changed nothing yet). Touched only from
    // the capture coroutine, so no locking is needed around the bitmap
    // itself; the boolean mirror is what the UI reads.
    private var doubleExposureGhost: Bitmap? = null

    private val _doubleExposureHasGhost = MutableStateFlow(false)
    val doubleExposureHasGhost: StateFlow<Boolean> = _doubleExposureHasGhost.asStateFlow()

    // UI-facing preview copy of the ghost, shown over the live viewfinder at
    // 50% before the second shot. A separate copy keeps Compose from drawing
    // a bitmap that capture later recycles; old copies are left to the GC.
    private val _doubleExposurePreview = MutableStateFlow<Bitmap?>(null)
    val doubleExposurePreview: StateFlow<Bitmap?> = _doubleExposurePreview.asStateFlow()

    // ── RAW capture mode ──────────────────────────────────────────────────
    // When true, the shutter routes through RawCapture.captureDng() instead of
    // the JPEG ImageCapture path. Capability-checked per lens via the catalog:
    // RAW is only offered when the currently-selected lens advertises RAW_SENSOR.

    private val _rawModeEnabled = MutableStateFlow(false)
    val rawModeEnabled: StateFlow<Boolean> = _rawModeEnabled.asStateFlow()

    // True when the currently selected lens can actually emit RAW frames.
    private val _rawAvailableForCurrentLens = MutableStateFlow(false)
    val rawAvailableForCurrentLens: StateFlow<Boolean> = _rawAvailableForCurrentLens.asStateFlow()

    // ── OEM extension mode (HDR / Night / Bokeh / Auto) ───────────────────
    // NONE keeps the manual physical-lens routing. Any other value lets the
    // OEM extension own sensor selection. Availability is device-specific and
    // cached after the first probe.

    private val _activeExtension = MutableStateFlow(CaptureExtension.NONE)
    val activeExtension: StateFlow<CaptureExtension> = _activeExtension.asStateFlow()

    private val _availableExtensions = MutableStateFlow<Set<CaptureExtension>>(setOf(CaptureExtension.NONE))
    val availableExtensions: StateFlow<Set<CaptureExtension>> = _availableExtensions.asStateFlow()

    private val _extensionsProbeDone = MutableStateFlow(false)
    val extensionsProbeDone: StateFlow<Boolean> = _extensionsProbeDone.asStateFlow()

    private var shutterSound: MediaActionSound? = null

    // Held so onCleared() can unregister the MediaStore observer we install in
    // init. Nullable so a registration failure in init leaves the slot null and
    // onCleared() can no-op cleanly without an NPE.
    private var mediaStoreObserver: ContentObserver? = null

    // Held while a debounced MediaStore-driven refresh is in flight so a burst
    // of notifications (e.g. Google Photos doing a bulk insert, the system
    // MediaScanner noticing an unrelated Pictures/ change) collapses into one
    // directory rescan instead of N concurrent ones. Reset by the debounced
    // coroutine when it completes.
    private var pendingGalleryRefresh: Job? = null

    init {
        viewModelScope.launch {
            try {
                prefsRepo.settingsFlow.first().let { saved ->
                    _rawModeEnabled.value = saved.rawModeEnabled
                    _aspectRatio.value = saved.aspectRatio
                    _activeLookId.value = saved.activeLookId
                    _flashMode.value = saved.flashMode
                    _gridMode.value = saved.gridMode
                    _gridLinesVisible.value = saved.gridLinesVisible
                    _shutterSoundEnabled.value = saved.shutterSoundEnabled
                    _showGalleryFrame.value = saved.showGalleryFrame
                    _uiStyle.value = saved.uiStyle
                    _selfTimerMode.value = saved.selfTimerMode
                    _doubleExposureActive.value = saved.doubleExposureActive
                    _isFrontCamera.value = saved.isFrontCamera
                    _activeExtension.value = saved.activeExtension
                    _selectedLensRole.value = saved.selectedLensRole
                    _outputResolution.value = saved.outputResolution
                    _filmStyleScrollIndex.value = saved.filmStyleScrollIndex
                    _filmStyleScrollOffset.value = saved.filmStyleScrollOffset
                    _favoritePhotos.value = saved.favoritePhotoNames
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the safe defaults if the preference store is corrupt or
                // temporarily unavailable. The camera should still start rather
                // than fail its ViewModel coroutine silently.
                Log.e("CameraViewModel", "Failed to load saved camera settings", e)
            } finally {
                // Do this even after a preference-store failure: the safe
                // NORMAL defaults still allow the camera to start, and the
                // preview is never created mid-route switch.
                _settingsLoaded.value = true
            }
        }

        // Preload LUTs off the main thread so captures never pay the
        // synchronous CubeLutParser cost. Each `.cube` asset parse is
        // ~50–150 ms of asset I/O + per-element normalisation; without this
        // warm-up the user-visible penalty lands on whichever preset they
        // capture first after opening the app. The coroutine runs in parallel
        // with the settings load above — both share viewModelScope and are
        // cancellable if the ViewModel is cleared before they finish.
        // loadLut already wraps CubeLutParser.parse in its own try/catch and
        // returns null on a per-preset failure, so a single bad .cube asset
        // can't poison the whole warm-up without us adding any extra guards.
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            // Catalog first: the first composition reads the registry on the
            // Main thread (previewRenderParams / isPassThroughLook), which
            // would run this lazy's asset I/O on Main if it wins the race.
            // Initializing here keeps that Main-thread hit to a short
            // synchronized-lazy wait instead of full JSON parsing.
            // Same warm-up for the catalog itself: `assets/cameras/` is read
            // and parsed once here so the Film-Style picker never blocks on
            // asset I/O the first time it is opened.
            _lookCatalog.value = cameraProfileRegistry.catalog()
            // Order matters for cold start: the PERSISTED look parses first,
            // so the restored viewfinder is graded as soon as possible; the
            // remaining presets warm up behind it. (Parsing in enum order
            // first meant the user's look — often mid-list — waited behind
            // every earlier preset's parse on every cold start.)
            loadLut(app, _activeLookId.value)
            // Catalog order, not enum order: this also warms the LUT of any
            // user-authored look, which the enum cannot describe at all.
            for (entry in _lookCatalog.value) {
                loadLut(app, entry.id)
            }
        }

        // ── ProcessCameraProvider warm-up (parallel with settings load) ──
        // getInstance() starts the CameraX init (which itself schedules the
        // camera-availability streams) but does NOT bind anything and is
        // safe to call off the main thread. The preview bind in
        // CameraPreviewView pays this future anyway; fetching it here too
        // overlaps that 50–200 ms with the DataStore settings load instead
        // of running it strictly after, so the first frame lands sooner.
        // Only the first future is kept (the future is a process-wide
        // singleton — subsequent getInstance calls return the same one).
        viewModelScope.launch(Dispatchers.IO) {
            try {
                cameraProviderWarmupFuture =
                    androidx.camera.lifecycle.ProcessCameraProvider.getInstance(getApplication()).get()
            } catch (e: Exception) {
                // CameraX init failure must never block startup — the bind
                // path has its own recovery/retry handling.
                Log.e("CameraViewModel", "ProcessCameraProvider warm-up failed", e)
            }
        }

        // ── MediaStore sync ─────────────────────────────────────────────────
        // Register a ContentObserver on the shared image collection so that
        // deletions or insertions made in OTHER gallery apps (Google Photos,
        // the system Files app, OEM gallery, etc.) propagate into our in-app
        // gallery *immediately* instead of waiting for the next launch or the
        // next in-app capture. Without this observer the in-app filmstrip
        // silently diverges from the device's Pictures/ZoomBoxCamera folder
        // — a delete in Google Photos leaves a stale thumbnail in this app
        // until relaunch.
        //
        // notifyForDescendants = true so notifications for the public tree
        // (including subfolders like Pictures/ZoomBoxCamera/RAW/) bubble up.
        // We pass a main-Looper Handler so onChange runs on the main thread
        // and we dispatch the IO re-scan via viewModelScope — `getApplication`
        // is safe to call from init because AndroidViewModel caches the
        // application reference at construction time.
        try {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    // Cancel any refresh that's still waiting out its debounce
                    // window so a burst of notifications (Google Photos bulk
                    // insert, system MediaScanner noticing other Pictures/…
                    // changes) collapses into a single rescan instead of N
                    // concurrent reads racing on the same disk.
                    pendingGalleryRefresh?.cancel()
                    pendingGalleryRefresh = viewModelScope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(150.milliseconds)
                        _capturedPhotos.value = photoStore.listPhotos(skipOrphanCleanup = _isCapturing.value)
                    }
                }
            }
            getApplication<Application>().contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                /* notifyForDescendants = */ true,
                observer
            )
            mediaStoreObserver = observer
        } catch (e: Exception) {
            // Some test harnesses / vendor content providers can refuse observer
            // registration — log and continue. The gallery still works, it just
            // falls back to the existing capture/delete/launch refresh path.
            Log.e("CameraViewModel", "Failed to register MediaStore observer", e)
        }

        // ── Physical rotation tracking ────────────────────────────────────
        // Display.getRotation() stays ROTATION_0 while the activity is locked
        // to portrait, so the sensor-based OrientationEventListener is the
        // only reliable source of "which way is down" for the capture
        // pipeline. The degree → Surface-rotation mapping below matches what
        // ImageCapture.setTargetRotation documents, but with a widened
        // portrait dead-zone (±60° instead of ±45°) so a slight tilt doesn't
        // snap icons/capture straight into landscape: 0° → ROTATION_0,
        // 60–120° → ROTATION_270, 120–240° → ROTATION_180, 240–300° →
        // ROTATION_90.
        try {
            orientationListener = object : OrientationEventListener(getApplication()) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) return
                    val rotation = when (orientation) {
                        in 60 until 120 -> Surface.ROTATION_270
                        in 120 until 240 -> Surface.ROTATION_180
                        in 240 until 300 -> Surface.ROTATION_90
                        else -> Surface.ROTATION_0
                    }
                    if (rotation != _physicalRotation.value) _physicalRotation.value = rotation
                }
            }.apply { enable() }
        } catch (e: Exception) {
            // A failed sensor registration shouldn't kill the camera; captures
            // simply fall back to ROTATION_0 (portrait).
            Log.e("CameraViewModel", "Failed to start orientation listener", e)
        }
    }

    fun loadPhotos(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val fresh = photoStore.listPhotos(skipOrphanCleanup = _isCapturing.value)
            _capturedPhotos.value = fresh
            // Lazily prune favorites for photos that no longer exist.
            val liveNames = fresh.map { it.name }.toSet()
            if (_favoritePhotos.value.any { it !in liveNames }) {
                _favoritePhotos.value = _favoritePhotos.value intersect liveNames
            }
        }
    }

    fun getCurrentLensProfile(): eu.indukto.zoombox.zoom.LensProfile? {
        val catalog = lensCatalogResult ?: return null
        return when (_selectedLensRole.value) {
            eu.indukto.zoombox.zoom.LensRole.ULTRA_WIDE -> catalog.ultraWide
            eu.indukto.zoombox.zoom.LensRole.PRIMARY -> catalog.primary
            eu.indukto.zoombox.zoom.LensRole.TELE -> catalog.tele
        }
    }

    fun setAvailableFocalLengths(lengths: List<Float>) {
        if (lengths.isNotEmpty() && lengths != _availableFocalLengths.value) {
            _availableFocalLengths.value = lengths
            recalculateState()
        }
    }

    fun setLensCatalogResult(result: LensCatalog.CatalogResult) {
        lensCatalogResult = result
        _lensCatalogReady.value = true
        Log.i("LensSwitch", "Catalog loaded | UW=${result.ultraWide?.equivFocalMm}mm(${result.ultraWide?.physicalCameraId}) " +
            "PRI=${result.primary?.equivFocalMm}mm(${result.primary?.physicalCameraId}) " +
            "TELE=${result.tele?.equivFocalMm}mm(${result.tele?.physicalCameraId})")
        // The default _selectedLensRole is PRIMARY (24mm-ish). On devices
        // without a primary-class lens the initial preview stays black
        // because the binding fails silently. Auto-correct the initial
        // selection to the first available back-facing lens so the
        // viewfinder lights up at app start even without a 24mm hardware
        // camera. Mirrors the user's bug: "Ich habe keine Kamera '24' —
        // die App switcht beim Start zu dieser Kamera".
        ensureSelectedLensAvailable()
        recalculateState()
        refreshRawAvailabilityForCurrentLens()
    }

    /**
     * Auto-correction for the initial lens selection: if the currently
     * selected role isn't backed by a physical lens on this device, step
     * down the priority ladder PRIMARY → ULTRA_WIDE → TELE and pick the
     * first role the catalog actually has. If the device has no back-facing
     * lenses at all, leave the selection unchanged and let the preview's
     * DEFAULT_BACK_CAMERA fallback path handle the binding.
     */
    private fun ensureSelectedLensAvailable() {
        val catalog = lensCatalogResult ?: return
        val current = _selectedLensRole.value
        val currentAvailable = when (current) {
            LensRole.ULTRA_WIDE -> catalog.ultraWide != null
            LensRole.PRIMARY -> catalog.primary != null
            LensRole.TELE -> catalog.tele != null
        }
        if (currentAvailable) return

        val fallback = when {
            catalog.primary != null -> LensRole.PRIMARY
            catalog.ultraWide != null -> LensRole.ULTRA_WIDE
            catalog.tele != null -> LensRole.TELE
            else -> return  // no back cameras; leave selection for the
                             // preview's DEFAULT_BACK_CAMERA path
        }
        Log.i("LensSwitch", "Auto-correct: ${current.name} not available → fallback to ${fallback.name}")
        _selectedLensRole.value = fallback
        viewModelScope.launch { prefsRepo.saveSelectedLensRole(fallback) }
        // Mirror cycleLens(): bump the switch trigger so the CameraPreviewView
        // re-keys and the binding re-fires against the corrected role.
        _lensSwitchTrigger.value = _lensSwitchTrigger.value + 1
        _digitalZoomRatio.value = 1.0f
    }

    fun setZoom(ratio: Float) {
        // Digital zoom is deliberately primary-lens-only: the zoom box is the
        // crop model of the primary sensor, and ultra-wide/tele frame at their
        // native FOV. The pinch gesture is disabled outside primary in
        // CameraUi's zoomEnabled so it never buzzes with no visible effect —
        // the reported "zoom vibrates but nothing happens" confusion.
        // Front camera excluded too: single-lens, and a zoom accepted here
        // would only leak stale into the next rear session.
        if (_isFrontCamera.value || _selectedLensRole.value != LensRole.PRIMARY) return
        val clampedRatio = ratio.coerceIn(
            ZoomBoxCalculator.MIN_ZOOM_RATIO,
            ZoomBoxCalculator.MAX_ZOOM_RATIO
        )
        _digitalZoomRatio.value = clampedRatio
        recalculateState()
    }

    /**
     * Cycle through physical lenses regardless of catalog availability.
     * The preview binding in CameraPreviewView will fallback gracefully if a lens isn't found.
     */
    fun cycleLens() {
        // Front camera has only one lens — there is nothing to cycle to.
        // Bump out before the state machine runs so the BubbleRow in
        // CameraUi doesn't flicker through 13/24/116 mm while the user is
        // on selfie mode. The UI also gates the click, but guarding here
        // is defense-in-depth in case a future screen subscribes
        // directly to _selectedLensRole.
        if (_isFrontCamera.value) return
        val catalog = lensCatalogResult
        val availableRoles = mutableListOf<LensRole>()
        if (catalog?.primary != null) availableRoles.add(LensRole.PRIMARY)
        if (catalog?.ultraWide != null) availableRoles.add(LensRole.ULTRA_WIDE)
        if (catalog?.tele != null) availableRoles.add(LensRole.TELE)
        if (availableRoles.isEmpty()) return
        val currentIndex = availableRoles.indexOf(_selectedLensRole.value)
        val nextRole = availableRoles[(currentIndex + 1) % availableRoles.size]
        Log.i("LensSwitch", "User switch: ${_selectedLensRole.value.name} → ${nextRole.name}")
        _selectedLensRole.value = nextRole
        viewModelScope.launch { prefsRepo.saveSelectedLensRole(nextRole) }
        _lensSwitchTrigger.value = _lensSwitchTrigger.value + 1
        _digitalZoomRatio.value = 1.0f
        recalculateState()
        refreshRawAvailabilityForCurrentLens()
        // Switching lens invalidates the per-lens extension availability; reset
        // the probe so the UI re-queries against the new logical camera.
        _extensionsProbeDone.value = false
        _availableExtensions.value = setOf(CaptureExtension.NONE)
        _activeExtension.value = CaptureExtension.NONE
        viewModelScope.launch { prefsRepo.saveActiveExtension(CaptureExtension.NONE) }
    }

    private fun recalculateState() {
        // Front camera is single-lens; back-camera focal / box-scale / role
        // state is meaningless there. Short-circuit prevents an earlier
        // rear-camera zoom from leaking into the front preview as the
        // zoom-box overlay + "24mm" label at line ~1421 of CameraUi.kt.
        // Scale is forced to 1 so a stale rear zoom can never draw a zoom box
        // on the selfie preview.
        if (_isFrontCamera.value) {
            _boxScale.value = 1f
            return
        }
        val catalog = lensCatalogResult
        val primaryFocalMm = catalog?.primary?.equivFocalMm ?: 24f
        val ultraWideFocalMm = catalog?.ultraWide?.equivFocalMm ?: 13.4f
        val teleFocalMm = catalog?.tele?.equivFocalMm ?: 116.2f

        val selectedRole = _selectedLensRole.value

        _previewLensRole.value = selectedRole
        _captureLensRole.value = selectedRole

        when (selectedRole) {
            LensRole.PRIMARY -> {
                val nativeFocal = primaryFocalMm
                val digitalZoom = _digitalZoomRatio.value
                val effectiveFocal = (nativeFocal * digitalZoom).toInt()
                _effectiveFocalLength.value = effectiveFocal
                val scale = FovMapper.boxScale(nativeFocal, effectiveFocal.toFloat())
                _boxScale.value = scale
            }
            LensRole.ULTRA_WIDE -> {
                val nativeFocal = ultraWideFocalMm.toInt()
                _effectiveFocalLength.value = nativeFocal
                _boxScale.value = 1f
            }
            LensRole.TELE -> {
                val nativeFocal = teleFocalMm.toInt()
                _effectiveFocalLength.value = nativeFocal
                _boxScale.value = 1f
            }
        }
    }

    fun setExposure(value: Float) { _exposure.value = value.coerceIn(-3.0f, 3.0f) }
    fun setTemperature(value: Float) { _temperature.value = value.coerceIn(-2.0f, 2.0f) }
    fun setTint(value: Float) { _tint.value = value.coerceIn(-2.0f, 2.0f) }

    /**
     * Selects the look named [lookId] from [CameraProfileRegistry.catalog].
     * The profile owns the default WB/exposure the picker resets the sliders
     * to, exactly like the enum used to — the bundled profiles mirror the
     * enum, so every existing look resets to the same values as before.
     * Unknown ids are ignored: they can't be selected again once rejected.
     */
    fun setLook(lookId: String) {
        val profile = cameraProfileRegistry.profileFor(lookId) ?: return
        _activeLookId.value = lookId
        viewModelScope.launch { prefsRepo.saveActiveLookId(lookId) }
        setTemperature(profile.look.temperature)
        setTint(profile.look.tint)
        setExposure(profile.look.exposure)
    }

    /**
     * Step the active look by [direction] slots in catalog order, wrapping at
     * the ends. Used by the viewfinder horizontal-swipe gesture so
     * consecutive swipes walk the whole picker grid then loop back.
     *
     * @param direction +1 advances to the next look (swipe left);
     *                  -1 advances to the previous look (swipe right).
     * Delegates to [setLook] so the new look's default exposure /
     * temperature / tint are applied exactly like a tap in the bottom-sheet
     * picker, and the choice is persisted.
     */
    fun cycleLook(direction: Int) {
        val ordered = lookCatalog.value.map { it.id }
        if (ordered.size <= 1) return
        val currentIndex = ordered.indexOf(_activeLookId.value).let { if (it < 0) 0 else it }
        val step = if (direction >= 0) 1 else -1
        val nextIndex = ((currentIndex + step) % ordered.size + ordered.size) % ordered.size
        val nextLook = ordered[nextIndex]
        if (nextLook == _activeLookId.value) return
        setLook(nextLook)
    }

    /**
     * Returns the parsed LUT the capture pipeline should use for [lookId],
     * loading and caching it on first use. The path comes from the
     * registry's profile (so a JSON-only look, or a look whose bundled
     * profile points somewhere else, grades the same way the viewfinder
     * does). Returns null when the look has no LUT or the asset cannot be
     * read — the pipeline then skips the LUT step and falls back to the
     * manual color filters only.
     */
    fun loadLut(context: Context, lookId: String): CubeLut? =
        loadLutByPath(context, lutPathFor(lookId))

    /** Enum-shaped wrapper around [loadLut]. */
    fun loadLut(context: Context, preset: FilmPreset): CubeLut? =
        loadLut(context, preset.profileId)

    private fun lutPathFor(lookId: String): String =
        cameraProfileRegistry.profileFor(lookId)?.look?.lutPath.orEmpty()

    /**
     * Loads the LUT the *live preview* should use for [lookId]. Honours the
     * JSON look profile's `lutPath`, so a profile that points at a different
     * `.cube` grades the viewfinder exactly like the capture pipeline.
     */
    fun loadPreviewLut(context: Context, lookId: String): CubeLut? =
        loadLutByPath(context, lutPathFor(lookId))

    /** Enum-shaped wrapper around [loadPreviewLut]. */
    fun loadPreviewLut(context: Context, preset: FilmPreset): CubeLut? =
        loadPreviewLut(context, preset.profileId)

    /** True when [lookId] grades nothing, i.e. the viewfinder stays unfiltered. */
    fun isPassThroughLook(lookId: String): Boolean =
        cameraProfileRegistry.isPassThrough(lookId)

    /**
     * The one resolver every back-end goes through: a bundled asset path, or the
     * `user:<file>.cube` form [UserLutStore] owns. Preview and capture must ask
     * here rather than reading `lutPath` themselves, or a user LUT would grade
     * the viewfinder and not the saved JPEG.
     */
    private fun loadLutByPath(context: Context, lutPath: String): CubeLut? {
        // Pass-through / no-grade preset (e.g. NORMAL): skip the parser
        // and the asset I/O entirely. Returning null here is what tells
        // both the live GL preview (`LutPreviewView.setLut(null)`) and
        // the post-capture `applyRetroFilter` (the `currentLut != null`
        // OR-chain guard) to skip the LUT step.
        if (lutPath.isBlank()) return null
        cachedLuts[lutPath]?.let { return it }
        return try {
            val lut = if (UserLutStore.isUserPath(lutPath)) {
                // Authoritative, with no asset fallback: if an imported file is
                // missing, grading nothing is honest, while silently falling
                // back to an asset of the same name would be a different look.
                CubeLutParser.parse(UserLutStore.fileFor(context, lutPath) ?: return null)
            } else {
                CubeLutParser.parse(lutPath, context)
            }
            cachedLuts[lutPath] = lut
            lut
        } catch (e: Exception) {
            Log.e("CameraViewModel", "Failed to load LUT $lutPath", e)
            null
        }
    }

    /**
     * The render snapshot the *live viewfinder* should show for [lookId].
     * Goes through the same [CameraProfileRegistry] as the capture pipeline
     * (`renderParamsFor`), so JSON look profiles drive preview and capture
     * from one source of truth: the viewfinder can no longer drift from the
     * saved JPEG when a profile is tweaked in `assets/cameras/`. An id with
     * no bundled profile falls back to the neutral NORMAL look instead of
     * failing the composition.
     */
    fun previewRenderParams(
        lookId: String,
        temperature: Float,
        tint: Float,
        exposure: Float
    ): RetroRenderParams {
        // An open draft owns the viewfinder — that live feedback is the whole
        // point of editing on the camera screen. WB/exposure stay the user's:
        // a profile's values are slider *defaults*, never baked grading.
        _lookDraft.value?.let { draft ->
            return draft.look.copy(temperature = temperature, tint = tint, exposure = exposure)
        }
        return cameraProfileRegistry.renderParamsFor(lookId, temperature, tint, exposure)
            ?: cameraProfileRegistry.renderParamsFor(
                FilmPreset.NORMAL, temperature, tint, exposure
            )
    }

    // ── Look editor ────────────────────────────────────────────────────────

    /**
     * Opens the editor on a draft.
     *
     * Every look edits in place under its own id: a null [sourceId] starts a
     * blank look (the id is minted on save), otherwise the draft keeps the
     * source id and saving overwrites that look — including bundled looks,
     * whose edits land as a user override file shadowing the shipped grade.
     * The shipped assets themselves are never written to; deleting the
     * override restores the factory grade (see [restoreBundledLook]).
     */
    fun beginLookDraft(sourceId: String? = null) {
        val source = sourceId?.let { cameraProfileRegistry.profileFor(it) }
        if (sourceId == null || source == null) {
            val neutral = RetroRenderParams()
            _lookDraft.value = LookDraft(
                id = null,
                displayName = "",
                look = neutral,
                initialLook = neutral
            )
            return
        }
        val factory = cameraProfileRegistry.assetProfileFor(sourceId)
        _lookDraft.value = LookDraft(
            id = sourceId,
            displayName = source.displayName,
            look = source.look,
            basedOnId = sourceId,
            basedOnLabel = source.displayName,
            initialLook = source.look,
            factoryLook = factory?.look,
            factoryName = factory?.displayName
        )
    }

    /** Live edit from an editor slider; the viewfinder follows on the next frame. */
    fun updateLookDraft(look: RetroRenderParams) {
        _lookDraft.value = _lookDraft.value?.copy(look = look)
    }

    fun updateLookDraftName(name: String) {
        _lookDraft.value = _lookDraft.value?.copy(displayName = name)
    }

    /**
     * Restores the open draft to the grading it started from: the saved
     * look's snapshot for an edit, neutral for a blank look. Only the grading (sliders + LUT) is restored — the name
     * the user typed stays, so a reset never eats the title of a new look.
     * A no-op when the draft is already clean, and it never touches disk:
     * the saved look only changes on save.
     */
    fun resetLookDraft() {
        _lookDraft.value = _lookDraft.value?.let { draft ->
            if (!draft.isDirty) draft else draft.copy(look = draft.initialLook)
        }
    }

    /**
     * Points the open draft at a `.cube` the user picked from the device.
     *
     * Returns false — with the draft untouched — when the document is not a
     * readable LUT, so the editor can say so instead of saving a look that
     * grades nothing. The file itself is copied into the app's own storage
     * first; see [UserLutStore.import] for why.
     *
     * Reads and parses the picked document: call it off the main thread.
     */
    fun importDraftLut(context: Context, uri: Uri): Boolean {
        val draft = _lookDraft.value ?: return false
        val path = UserLutStore.import(context, uri) ?: return false
        _lookDraft.value = draft.copy(look = draft.look.copy(lutPath = path))
        return true
    }

    /**
     * Drops the draft's LUT, leaving whatever the sliders describe. The imported
     * file stays on disk: another look may point at it.
     */
    fun clearDraftLut() {
        _lookDraft.value = _lookDraft.value?.let {
            it.copy(look = it.look.copy(lutPath = ""))
        }
    }

    /** Abandons the edit. Nothing was written, so the catalog is untouched. */
    fun cancelLookDraft() {
        _lookDraft.value = null
    }

    /**
     * Writes the open draft to `filesDir/looks/`, refreshes the catalog and
     * makes the saved look active, so the user immediately sees what they
     * built instead of having to hunt for it in the picker.
     *
     * A draft with an id overwrites that look — including bundled ids, where
     * the file becomes the user override shadowing the shipped grade. A
     * blank draft mints a fresh id that avoids every id the catalog and the
     * directory already own, so a new look can never land on a shipped id by
     * accident.
     *
     * Returns the look's id, or null when the draft is unnamed or the write
     * failed (a failed write must leave the editor open, not lose the edit).
     */
    fun saveLookDraft(): String? {
        val draft = _lookDraft.value ?: return null
        val name = LookDraftValidator.sanitizeName(draft.displayName)
        if (!LookDraftValidator.isValidName(name)) return null

        val id = draft.id ?: run {
            val taken = cameraProfileRegistry.catalog().mapTo(mutableSetOf()) { it.id }
            // Ids that exist on disk but are not selectable — an unparsable document,
            // say — count as taken too, or a new look could be minted onto that file
            // name and silently destroy whatever was in it.
            taken += userLookStore.ids()
            userLookStore.uniqueId(name, taken)
        }
        val profile = CameraProfile(
            id = id,
            displayName = name,
            category = UserLookStore.CATEGORY,
            // Clamp on the way in rather than in the sliders: the file is what
            // has to stay in range, whatever the UI happened to allow.
            look = LookDraftValidator.clampLook(draft.look)
        )
        if (!userLookStore.save(profile)) return null

        // The look may point at a LUT whose file just changed, so drop it
        // from the parse cache and let the preview re-read it.
        if (profile.look.lutPath.isNotBlank()) cachedLuts.remove(profile.look.lutPath)
        cameraProfileRegistry.refresh()
        _lookCatalog.value = cameraProfileRegistry.catalog()
        _lookDraft.value = null
        setLook(id)
        return id
    }

    /**
     * Deletes a user look and forgets everything cached about it.
     *
     * For a bundled id this deletes the user override, so the shipped grade
     * shows again: the selection stays on the same id and an open draft
     * returns to the factory grade instead of closing. For a look the user
     * authored from scratch the entry is gone, so an active selection falls
     * back to the pass-through look — leaving the id in place would grade
     * the viewfinder with the neutral fallback while the picker showed
     * nothing selected, the kind of divergence that reads as "the app lost
     * my look".
     */
    fun deleteUserLook(id: String): Boolean {
        val lutPath = cameraProfileRegistry.profileFor(id)?.look?.lutPath.orEmpty()
        if (!userLookStore.delete(id)) return false
        if (lutPath.isNotBlank()) cachedLuts.remove(lutPath)
        cameraProfileRegistry.refresh()
        _lookCatalog.value = cameraProfileRegistry.catalog()
        val draft = _lookDraft.value
        if (draft?.id == id) {
            val factory = cameraProfileRegistry.assetProfileFor(id)
            _lookDraft.value = if (factory == null) {
                null
            } else {
                if (factory.look.lutPath.isNotBlank()) cachedLuts.remove(factory.look.lutPath)
                draft.copy(
                    displayName = factory.displayName,
                    look = factory.look,
                    initialLook = factory.look,
                    factoryLook = factory.look,
                    factoryName = factory.displayName
                )
            }
        }
        if (_activeLookId.value == id && factoryIsGone(id)) setLook(FilmPreset.NORMAL.profileId)
        return true
    }

    /** True when [id] names no selectable look anymore (a deleted custom look). */
    private fun factoryIsGone(id: String): Boolean =
        cameraProfileRegistry.entryFor(id) == null

    /**
     * Restores a bundled look to its shipped grade: deletes the user
     * override, refreshes the catalog and returns an open draft to the
     * factory grade with the editor left open. The selection stays on the
     * same id throughout. Returns false when there was no override to
     * remove or the id is not a bundled look.
     */
    fun restoreBundledLook(id: String): Boolean {
        val factory = cameraProfileRegistry.assetProfileFor(id) ?: return false
        val hadOverride = cameraProfileRegistry.hasUserOverride(id)
        val draft = _lookDraft.value
        val draftLut = draft?.takeIf { it.id == id }?.look?.lutPath.orEmpty()
        if (!userLookStore.delete(id)) {
            // No file on disk: still return an open draft to factory so a
            // restore tap never looks dead, but report whether an override
            // actually existed.
            if (draft?.id == id && draft.factoryLook != null) {
                _lookDraft.value = draft.copy(
                    displayName = factory.displayName,
                    look = factory.look,
                    initialLook = factory.look
                )
            }
            return hadOverride
        }
        if (draftLut.isNotBlank()) cachedLuts.remove(draftLut)
        if (factory.look.lutPath.isNotBlank()) cachedLuts.remove(factory.look.lutPath)
        cameraProfileRegistry.refresh()
        _lookCatalog.value = cameraProfileRegistry.catalog()
        if (draft?.id == id) {
            _lookDraft.value = draft.copy(
                displayName = factory.displayName,
                look = factory.look,
                initialLook = factory.look,
                factoryLook = factory.look,
                factoryName = factory.displayName
            )
        }
        return true
    }

    /** The user's own looks, in catalog order. */
    fun userLooks(): List<LookEntry> = _lookCatalog.value.filter { it.isUser }

    /**
     * Loads the LUT the live preview should show for an arbitrary path — the
     * editor needs it because a draft of a bundled look still grades through
     * its source look's `.cube` before anything is saved to disk.
     */
    fun previewLutForPath(context: Context, lutPath: String): CubeLut? =
        loadLutByPath(context, lutPath)

    fun toggleFlash() {
        _flashMode.value = (_flashMode.value + 1) % 3
        viewModelScope.launch { prefsRepo.saveFlashMode(_flashMode.value) }
    }
    /**
     * Direct flash-mode setter for the Settings page segmented control.
     * 0 = Auto, 1 = On, 2 = Off. Out-of-range values are coerced so a
     * stale DataStore int can never strand the flash in an unknown state.
     */
    fun setFlashMode(mode: Int) {
        val clamped = mode.coerceIn(0, 2)
        if (_flashMode.value == clamped) return
        _flashMode.value = clamped
        viewModelScope.launch { prefsRepo.saveFlashMode(clamped) }
    }
    fun toggleCamera() {
        // A ghost from the rear lens over a selfie (or the reverse) is a
        // compositing accident, not a double exposure: drop it with the lens.
        clearDoubleExposureGhost()
        val nowFront = !_isFrontCamera.value
        _isFrontCamera.value = nowFront
        viewModelScope.launch { prefsRepo.saveIsFrontCamera(nowFront) }
        if (nowFront) {
            // The front camera is single-lens. Reset zoom-related state so
            // a back-camera zoom (boxScale < 0.99) doesn't carry into the
            // selfie preview as a stale zoom-box overlay. _selectedLensRole
            // is left alone — the user typically flips back-and-forth and
            // we want them to land where they were last on the rear side.
            _digitalZoomRatio.value = 1.0f
            _boxScale.value = 1f
        }
        // Always re-run recalculateState: short-circuits on front (so the
        // reset values above stick), recomputes on rear transition.
        recalculateState()
    }
    fun setGridMode(mode: GridMode) {
        // Picking a style in Settings always shows the grid again.
        val modeChanged = _gridMode.value != mode
        val becameVisible = !_gridLinesVisible.value
        if (modeChanged) _gridMode.value = mode
        if (becameVisible) _gridLinesVisible.value = true
        if (!modeChanged && !becameVisible) return
        viewModelScope.launch {
            if (modeChanged) prefsRepo.saveGridMode(mode)
            if (becameVisible) prefsRepo.saveGridLinesVisible(true)
        }
    }

    /** Viewfinder quick-button toggle: grid on/off with the chosen style. */
    fun toggleGridLines() {
        _gridLinesVisible.value = !_gridLinesVisible.value
        viewModelScope.launch { prefsRepo.saveGridLinesVisible(_gridLinesVisible.value) }
    }
    fun setShutterSoundEnabled(enabled: Boolean) {
        if (_shutterSoundEnabled.value == enabled) return
        _shutterSoundEnabled.value = enabled
        viewModelScope.launch { prefsRepo.saveShutterSound(enabled) }
    }
    fun toggleGalleryFrame() {
        _showGalleryFrame.value = !_showGalleryFrame.value
        viewModelScope.launch { prefsRepo.saveGalleryFrame(_showGalleryFrame.value) }
    }

    fun setUiStyle(style: UiStyle) {
        _uiStyle.value = style
        viewModelScope.launch { prefsRepo.saveUiStyle(style) }
    }
    fun cycleSelfTimer() {
        _selfTimerMode.value = when (_selfTimerMode.value) { 0 -> 3; 3 -> 10; else -> 0 }
        viewModelScope.launch { prefsRepo.saveSelfTimerMode(_selfTimerMode.value) }
    }
    /**
     * Direct self-timer setter for the Settings page segmented control.
     * Only 0 (off), 3 and 10 are valid — anything else is ignored so the
     * countdown logic in CameraUi (`repeat(selfTimerMode)`) stays safe.
     */
    fun setSelfTimerMode(mode: Int) {
        if (mode != 0 && mode != 3 && mode != 10) return
        if (_selfTimerMode.value == mode) return
        _selfTimerMode.value = mode
        viewModelScope.launch { prefsRepo.saveSelfTimerMode(mode) }
    }
    fun toggleDoubleExposure() = setDoubleExposureEnabled(!_doubleExposureActive.value)

    /**
     * Turns the double-exposure effect on or off. Switching it off also drops
     * the retained ghost, so re-enabling starts a fresh sequence instead of
     * resurrecting whatever frame happened to be in memory before.
     */
    fun setDoubleExposureEnabled(enabled: Boolean) {
        if (_doubleExposureActive.value == enabled) return
        _doubleExposureActive.value = enabled
        if (!enabled) clearDoubleExposureGhost()
        viewModelScope.launch { prefsRepo.saveDoubleExposure(enabled) }
    }

    /** Drops the retained ghost frame, if any. Safe to call at any time. */
    fun clearDoubleExposureGhost() {
        _doubleExposurePreview.value = null
        val ghost = doubleExposureGhost ?: return
        doubleExposureGhost = null
        _doubleExposureHasGhost.value = false
        try {
            if (!ghost.isRecycled) ghost.recycle()
        } catch (_: Exception) {
            // Recycling a bitmap that a half-finished capture is still
            // sampling is the only realistic failure here, and losing the
            // ghost is the intended outcome anyway.
        }
    }

    /**
     * Composites this (already graded) frame over the retained ghost and
     * records the frame as the next ghost. Returns null when no ghost exists
     * yet — the first frame of a sequence is only retained as the ghost, so
     * the gallery holds fused frames alone. Returns [this] when the blend
     * fails, so a failed effect still saves the single frame instead of
     * dropping the shot — the caller keeps its `!==` recycle guard either
     * way.
     */
    private fun Bitmap.applyDoubleExposure(): Bitmap? {
        val previous = doubleExposureGhost
        if (previous == null || previous.isRecycled) {
            // First shot of a sequence: nothing to expose it over yet, so it
            // becomes the ghost the *next* shot composites onto. Nothing is
            // saved for this frame (the caller returns early on null).
            rememberAsDoubleExposureGhost()
            return null
        }
        val merged = try {
            DoubleExposure.blend(this, previous)
        } catch (e: Exception) {
            Log.e("CameraViewModel", "Double exposure blend failed", e)
            null
        }
        // Pair complete: drop the ghost (and its 50% viewfinder preview) so
        // the overlay disappears after the second shot. The next shot starts a
        // fresh double-exposure pair.
        clearDoubleExposureGhost()
        return merged ?: this
    }

    /** Copies this frame into the retained ghost slot, freeing the old one. */
    private fun Bitmap.rememberAsDoubleExposureGhost() {
        val next = try {
            DoubleExposure.prepareGhost(this)
        } catch (e: Exception) {
            Log.e("CameraViewModel", "Double exposure ghost snapshot failed", e)
            null
        }
        val previous = doubleExposureGhost
        doubleExposureGhost = next
        _doubleExposureHasGhost.value = next != null
        _doubleExposurePreview.value = next?.let {
            try {
                it.copy(Bitmap.Config.ARGB_8888, false)
            } catch (e: Exception) {
                Log.e("CameraViewModel", "Double exposure preview copy failed", e)
                null
            }
        }
        if (previous != null && previous !== next && !previous.isRecycled) {
            try { previous.recycle() } catch (_: Exception) {}
        }
    }
    fun setAspectRatio(ratio: AspectRatio) {
        _aspectRatio.value = ratio
        viewModelScope.launch { prefsRepo.saveAspectRatio(ratio) }
    }

    /**
     * Switch between 0.8 MP digicam (softest/fastest), 3 MP (fast) and full
     * sensor resolution (archival) JPEG output. The new value is committed
     * to DataStore immediately so it survives a relaunch.
     */
    fun setOutputResolution(resolution: OutputResolution) {
        _outputResolution.value = resolution
        viewModelScope.launch { prefsRepo.saveOutputResolution(resolution) }
    }

    /**
     * Restore the capture and viewfinder settings to their factory defaults.
     * Used by the Settings "Reset to defaults" row. The interface style is
     * deliberately kept: the picker lives on the first-run setup screen, so
     * resetting it here would leave no way to choose again. Lens / preset /
     * camera side (selectedLensRole, activePreset, isFrontCamera, film-strip
     * scroll) is also session state, not a setting.
     *
     * @return the coroutine that persists the new values, so a test can join
     *   the nine-edit write chain instead of polling for it. UI callers ignore
     *   the return value.
     */
    fun resetSettingsToDefaults(): Job {
        _rawModeEnabled.value = false
        _aspectRatio.value = AspectRatio.DEFAULT
        _outputResolution.value = OutputResolution.THREE_MEGAPIXEL
        _gridMode.value = GridMode.THIRDS
        _gridLinesVisible.value = true
        _shutterSoundEnabled.value = true
        _selfTimerMode.value = 0
        _flashMode.value = 0
        _showGalleryFrame.value = false
        _activeExtension.value = CaptureExtension.NONE
        setDoubleExposureEnabled(false)
        clearDoubleExposureGhost()
        return viewModelScope.launch {
            prefsRepo.saveRawMode(false)
            prefsRepo.saveAspectRatio(AspectRatio.DEFAULT)
            prefsRepo.saveOutputResolution(OutputResolution.THREE_MEGAPIXEL)
            prefsRepo.saveGridMode(GridMode.THIRDS)
            prefsRepo.saveGridLinesVisible(true)
            prefsRepo.saveShutterSound(true)
            prefsRepo.saveSelfTimerMode(0)
            prefsRepo.saveFlashMode(0)
            prefsRepo.saveGalleryFrame(false)
            prefsRepo.saveActiveExtension(CaptureExtension.NONE)
        }
        // RAW off is always legal, so no availability re-check needed here.
    }
    fun setSelectedPhoto(file: File?) { _selectedPhoto.value = file }

    // ── Gallery redesign state ──────────────────────────────────────────
    // Multi-select (grid selection mode). Paths, not Files, so selection
    // survives list refreshes that swap File instances for the same photo.
    private val _gallerySelection = MutableStateFlow<Set<String>>(emptySet())
    val gallerySelection: StateFlow<Set<String>> = _gallerySelection.asStateFlow()

    fun toggleGallerySelection(path: String) {
        _gallerySelection.value = if (path in _gallerySelection.value) {
            _gallerySelection.value - path
        } else {
            _gallerySelection.value + path
        }
    }
    fun clearGallerySelection() { _gallerySelection.value = emptySet() }

    // Starred photos, persisted by file name (survives reinstalls like the
    // public MediaStore mirror). Pruned lazily on load, never on toggle.
    private val _favoritePhotos = MutableStateFlow<Set<String>>(emptySet())

    fun isFavorite(file: File?): Boolean = file != null && file.name in _favoritePhotos.value

    fun toggleFavorite(file: File?) {
        if (file == null) return
        _favoritePhotos.value = if (file.name in _favoritePhotos.value) {
            _favoritePhotos.value - file.name
        } else {
            _favoritePhotos.value + file.name
        }
        viewModelScope.launch { prefsRepo.saveFavoritePhotoNames(_favoritePhotos.value) }
    }

    // Rotation-safe pending delete: the confirm dialog used to live in a
    // composable-local `remember`, so rotating with the dialog open silently
    // dropped it. The dialog now reads this flow.
    private val _pendingDelete = MutableStateFlow<File?>(null)
    val pendingDelete: StateFlow<File?> = _pendingDelete.asStateFlow()

    fun requestDelete(file: File?) { _pendingDelete.value = file }
    fun cancelDelete() { _pendingDelete.value = null }

    // Delete-undo: the raw bytes staged before deletion (capped so a
    // full-resolution capture can't blow the memory budget). `undoDelete`
    // writes them back through PhotoStore and refreshes the gallery.
    private data class DeletedBackup(val fileName: String, val bytes: ByteArray, val isDng: Boolean)
    private var lastDeletedBackup: DeletedBackup? = null
    private val _canUndoDelete = MutableStateFlow(false)
    val canUndoDelete: StateFlow<Boolean> = _canUndoDelete.asStateFlow()

    fun confirmDelete(context: Context, file: File) {
        _pendingDelete.value = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val bytes = runCatching { file.readBytes() }.getOrNull()
                val isDng = file.extension.lowercase() == "dng"
                lastDeletedBackup = if (bytes != null && bytes.size <= MAX_UNDO_BYTES) {
                    DeletedBackup(file.name, bytes, isDng)
                } else null
                deletePhotoInternal(file)
                _canUndoDelete.value = lastDeletedBackup != null
            } catch (e: Exception) { Log.e("CameraViewModel", "Error confirming delete", e) }
        }
    }

    fun undoDelete(context: Context) {
        val backup = lastDeletedBackup ?: return
        lastDeletedBackup = null
        _canUndoDelete.value = false
        viewModelScope.launch(Dispatchers.IO) {
            try {
                photoStore.restoreBytes(backup.fileName, backup.bytes, backup.isDng)
                _capturedPhotos.value = photoStore.listPhotos(skipOrphanCleanup = _isCapturing.value)
            } catch (e: Exception) { Log.e("CameraViewModel", "Error undoing delete", e) }
        }
    }

    fun dismissUndo() {
        lastDeletedBackup = null
        _canUndoDelete.value = false
    }

    // EXIF cache: per-page decode+EXIF used to run on the main thread inside
    // the pager. The UI calls `requestGalleryExif` and reads the cached
    // entry; parsing happens once per file on IO.
    private val _galleryExif = MutableStateFlow<Map<String, ExifData>>(emptyMap())

    fun requestGalleryExif(file: File?) {
        if (file == null || file.absolutePath in _galleryExif.value) return
        viewModelScope.launch(Dispatchers.IO) {
            val data = photoStore.readExif(file)
            _galleryExif.value = _galleryExif.value + (file.absolutePath to data)
        }
    }

    /**
     * Batch delete for multi-select. Deletes everything, rescans once, then
     * repairs selection: selected photo inside the deleted set advances to
     * the same index (or last, or closes the viewer when empty).
     */
    fun deleteGalleryFiles(context: Context, files: List<File>) {
        if (files.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                lastDeletedBackup = null
                _canUndoDelete.value = false
                val selected = _selectedPhoto.value
                val selectedIndex = if (selected != null && selected in files) {
                    _capturedPhotos.value.indexOf(selected)
                } else -1
                val deletedNames = files.map { it.name }.toSet()
                val refreshed = photoStore.deleteManyAndRefresh(
                    files, skipOrphanCleanup = _isCapturing.value
                )
                _capturedPhotos.value = refreshed
                _gallerySelection.value = emptySet()
                if (selectedIndex >= 0) {
                    _selectedPhoto.value = when {
                        selectedIndex in refreshed.indices -> refreshed[selectedIndex]
                        refreshed.isNotEmpty() -> refreshed.last()
                        else -> null
                    }
                } else if (selected != null && selected.name in deletedNames) {
                    _selectedPhoto.value = refreshed.firstOrNull()
                }
                // Drop favorites for photos that no longer exist.
                val liveNames = refreshed.map { it.name }.toSet()
                if (_favoritePhotos.value.any { it !in liveNames }) {
                    _favoritePhotos.value = _favoritePhotos.value intersect liveNames
                    prefsRepo.saveFavoritePhotoNames(_favoritePhotos.value)
                }
            } catch (e: Exception) { Log.e("CameraViewModel", "Error batch deleting", e) }
        }
    }

    // Shared single-delete choreography (stay-in-gallery advance), used by
    // both the legacy `deletePhoto` path and `confirmDelete`.
    private fun deletePhotoInternal(file: File) {
        val wasSelected = _selectedPhoto.value == file
        val insertionIndex = if (wasSelected) {
            _capturedPhotos.value.indexOf(file)
        } else -1
        val refreshed = photoStore.deleteAndRefresh(
            file,
            skipOrphanCleanup = _isCapturing.value
        )
        _capturedPhotos.value = refreshed
        if (wasSelected) {
            _selectedPhoto.value = when {
                insertionIndex in refreshed.indices -> refreshed[insertionIndex]
                refreshed.isNotEmpty() -> refreshed.last()
                else -> null
            }
        }
    }

    /**
     * Legacy scroll-position writer from the old horizontal LazyRow picker
     * (superseded by the grid picker, which needs no bookkeeping). Kept so
     * the persisted keys stay valid; currently uncalled.
     */
    fun saveFilmStyleScrollPosition(index: Int, offset: Int) {
        val safeIndex = index.coerceAtLeast(0)
        val safeOffset = offset.coerceAtLeast(0)
        if (_filmStyleScrollIndex.value == safeIndex &&
            _filmStyleScrollOffset.value == safeOffset
        ) return
        _filmStyleScrollIndex.value = safeIndex
        _filmStyleScrollOffset.value = safeOffset
        viewModelScope.launch { prefsRepo.saveFilmStyleScrollPosition(safeIndex, safeOffset) }
    }

    fun toggleTemperatureSlider() {
        _showTemperatureSlider.value = !_showTemperatureSlider.value
        if (_showTemperatureSlider.value) _showExposureSlider.value = false
    }

    fun toggleExposureSlider() {
        _showExposureSlider.value = !_showExposureSlider.value
        if (_showExposureSlider.value) _showTemperatureSlider.value = false
    }

    fun closeSliders() {
        _showTemperatureSlider.value = false
        _showExposureSlider.value = false
    }

    // ── RAW / Extension toggles ───────────────────────────────────────────

    /**
     * Toggle RAW capture mode. Refuses to enable RAW when the current lens
     * doesn't support it (the caller can also check [rawAvailableForCurrentLens]
     * to grey out the control).
     */
    fun toggleRawMode() {
        if (!_rawModeEnabled.value && !_rawAvailableForCurrentLens.value) return
        _rawModeEnabled.value = !_rawModeEnabled.value
        viewModelScope.launch { prefsRepo.saveRawMode(_rawModeEnabled.value) }
        // RAW bypasses OEM extensions by design (extensions produce processed
        // JPEGs); force NONE while RAW is on so the two don't conflict.
        if (_rawModeEnabled.value) {
            _activeExtension.value = CaptureExtension.NONE
            viewModelScope.launch { prefsRepo.saveActiveExtension(CaptureExtension.NONE) }
        }
    }

    /**
     * Select an OEM extension mode. Falls back to NONE if the mode isn't in
     * [availableExtensions] (probed at runtime).
     */
    fun setExtension(ext: CaptureExtension) {
        if (ext != CaptureExtension.NONE && ext !in _availableExtensions.value) return
        _activeExtension.value = ext
        viewModelScope.launch { prefsRepo.saveActiveExtension(ext) }
        // Extensions produce processed output, so RAW is mutually exclusive.
        if (ext != CaptureExtension.NONE) {
            _rawModeEnabled.value = false
            viewModelScope.launch { prefsRepo.saveRawMode(false) }
        }
    }

    /**
     * Refreshes the RAW availability flag based on the currently selected
     * lens. Called whenever the lens role changes or the catalog is refreshed.
     */
    fun refreshRawAvailabilityForCurrentLens() {
        val catalog = lensCatalogResult ?: return
        val currentLens = when (_selectedLensRole.value) {
            LensRole.ULTRA_WIDE -> catalog.ultraWide
            LensRole.PRIMARY -> catalog.primary
            LensRole.TELE -> catalog.tele
        }
        val supported = currentLens?.supportsRaw == true
        _rawAvailableForCurrentLens.value = supported
        // Auto-disable RAW if the user switches to a lens that can't do it.
        if (!supported && _rawModeEnabled.value) _rawModeEnabled.value = false
    }

    /**
     * Probes which OEM extensions the device advertises for the given camera.
     * Result is cached in [availableExtensions] and surfaced via [extensionsProbeDone]
     * so the UI can stop showing the loading affordance.
     */
    fun probeExtensions(
        context: Context,
        cameraProvider: androidx.camera.lifecycle.ProcessCameraProvider,
        logicalCameraId: String,
        isFrontCamera: Boolean,
        lifecycleOwner: androidx.lifecycle.LifecycleOwner
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val manager = PreviewSessionManager(context, lifecycleOwner)
                val available = manager.availableExtensions(cameraProvider, logicalCameraId, isFrontCamera)
                _availableExtensions.value = available
                if (_activeExtension.value !in available) _activeExtension.value = CaptureExtension.NONE
            } catch (e: Exception) {
                Log.e("CameraViewModel", "probeExtensions failed", e)
                _availableExtensions.value = setOf(CaptureExtension.NONE)
            } finally {
                _extensionsProbeDone.value = true
            }
        }
    }

    fun playShutterSound() {
        if (!_shutterSoundEnabled.value) return
        val sound = shutterSound ?: MediaActionSound().also {
            try { it.load(MediaActionSound.SHUTTER_CLICK) } catch (e: Exception) { Log.e("CameraViewModel", "Error loading shutter sound", e) }
            shutterSound = it
        }
        try { sound.play(MediaActionSound.SHUTTER_CLICK) } catch (e: Exception) { Log.e("CameraViewModel", "Error playing shutter sound", e) }
    }

    /**
     * RAW capture entry point. Routes the shutter through [RawCapture.captureDng],
     * inserts the resulting .dng into the gallery as image/x-adobe-dng, and —
     * because a DNG can't carry the retro filter — runs the companion JPEG
     * through the same [processAndSavePhoto] post-processing pipeline as a
     * normal shot so the gallery shows a correctly-oriented, filtered photo.
     */
    fun captureAndSaveRaw(
        context: Context,
        logicalCameraId: String,
        physicalCameraId: String,
        focalLengthMm: Int,
        boxWidthFraction: Float,
        screenWidth: Float,
        screenHeight: Float,
        captureLensNativeFocalMm: Float?
    ) {
        beginPostProcessing()
        // Mirror the timer onto the shutter-press state so the button visuals
        // (and `isRawCapturing` in CameraPreviewView) see "actively capturing"
        // until the Camera2 hardware callback fires. `_isCapturing` covers the
        // full pipeline including MediaStore save; `_captureInFlight` releases
        // earlier so the button doesn't feel stuck after the DNG lands.
        _captureInFlight.value = true
        RawCapture.captureDng(
            context = context,
            logicalCameraId = logicalCameraId,
            physicalCameraId = physicalCameraId,
            focalLengthMm = focalLengthMm,
            flashMode = _flashMode.value,
            // Sensor-tracked physical rotation (Display.getRotation() is
            // pinned to ROTATION_0 under the portrait lock).
            targetRotation = _physicalRotation.value,
            onCaptured = { dngFile, jpegFile ->
                // Release the shutter visual the instant the DNG lands on
                // disk. The DNG goes to the RAW/ gallery subfolder; the JPEG
                // companion then runs through the standard filter pipeline so
                // RAW capture produces the same retro/LUT look, zoom crop and
                // orientation as a normal shot.
                // No toast here: the JPEG path is silent on success, and the
                // RAW popup was inconsistent with the rest of the app.
                _captureInFlight.value = false
                // Hand the post-processing hold over: processAndSavePhoto
                // claims its own unit below, so releasing the RAW-level one
                // here keeps the count balanced instead of leaking a unit
                // that would pin `_isCapturing` (and `skipOrphanCleanup`) true
                // for the rest of the session.
                endPostProcessing()
                // Double exposure: the first frame of a sequence is only
                // retained as the blend ghost, so its DNG is dropped just
                // like its JPEG companion (skipped inside processAndSavePhoto)
                // — only fused frames are ever saved.
                val ghostOnlyFirstFrame =
                    _doubleExposureActive.value && !_doubleExposureHasGhost.value
                if (!ghostOnlyFirstFrame) {
                    photoStore.saveDng(dngFile)
                } else {
                    try { dngFile.delete() } catch (_: Exception) {}
                }
                if (jpegFile != null) {
                    // processAndSavePhoto manages `_isCapturing` and the
                    // gallery refresh itself (mirrors the JPEG path).
                    processAndSavePhoto(
                        context = context,
                        rawFile = jpegFile,
                        boxWidthFraction = boxWidthFraction,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight,
                        captureFocalLength = focalLengthMm,
                        captureLensNativeFocalMm = captureLensNativeFocalMm
                    )
                } else {
                    loadPhotos(context)
                }
            },
            onError = { e ->
                // Mirror: release the press on first line so a failure
                // doesn't leave the shutter disabled. Log-only, matching the
                // JPEG path which reports capture errors to logcat rather
                // than surfacing a popup.
                Log.e("CameraViewModel", "RAW capture failed", e)
                _captureInFlight.value = false
                endPostProcessing()
            }
        )
    }

    fun processAndSavePhoto(
        context: Context,
        rawFile: File,
        boxWidthFraction: Float,
        screenWidth: Float,
        screenHeight: Float,
        captureFocalLength: Int,
        captureLensNativeFocalMm: Float? = null
    ) {
        // Hardware has handed back the image (the caller was invoke from
        // `ImageCapture.OnImageSavedCallback`). Release the shutter-visual
        // state synchronously BEFORE flipping `_isCapturing` so the user
        // sees the button snap back even though the bitmap decode → EXIF
        // → crop → LUT → encode → save pipeline is still running in the
        // IO dispatcher below.
        endCapture()
        beginPostProcessing()
        val tStart = System.currentTimeMillis()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Serialise the whole post-capture pipeline. The shutter is
                // already free by this point, so a burst queues here instead
                // of running N multi-hundred-megabyte grade passes at once —
                // see capturePipelineLock for why that mattered.
                capturePipelineLock.withLock {
                    gradeAndSavePhoto(
                        context = context,
                        rawFile = rawFile,
                        boxWidthFraction = boxWidthFraction,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight,
                        captureFocalLength = captureFocalLength,
                        captureLensNativeFocalMm = captureLensNativeFocalMm
                    )
                }
            } catch (e: Exception) {
                Log.e("CameraViewModel", "Error processing photo", e)
            } catch (e: OutOfMemoryError) {
                // Last line of defence: an unrecoverable allocation failure
                // must drop this capture, not kill the app process.
                Log.e("CameraViewModel", "Out of memory processing photo; capture dropped", e)
            } finally {
                endPostProcessing()
                Log.i("CaptureTime", "processAndSavePhoto total=${System.currentTimeMillis() - tStart} ms")
            }
        }
    }

    /**
     * The decode → EXIF → crop → grade → frame → encode → save body of
     * [processAndSavePhoto], run under [capturePipelineLock]. Split out so the
     * lock wraps the whole thing without re-indenting the pipeline.
     */
    private suspend fun gradeAndSavePhoto(
        context: Context,
        rawFile: File,
        boxWidthFraction: Float,
        screenWidth: Float,
        screenHeight: Float,
        captureFocalLength: Int,
        captureLensNativeFocalMm: Float?
    ) {
        val currentAspectRatioMultiplier = _aspectRatio.value.heightToWidth
        var originalExposureTime = 0.0
        var originalIso = 0
        var exifOrientation = ExifInterface.ORIENTATION_NORMAL
        try {
            val e = ExifInterface(rawFile.absolutePath)
            originalExposureTime = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            originalIso = e.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
            exifOrientation = e.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: Exception) { Log.e("CameraViewModel", "Error reading original EXIF", e) }

        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(rawFile.absolutePath, opts)
        val origW = opts.outWidth
        val origH = opts.outHeight
        if (origW <= 0 || origH <= 0) return

        val (rotW, rotH) = when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_ROTATE_270 -> origH to origW
            else -> origW to origH
        }

        var curX = 0; var curY = 0; var curW = rotW; var curH = rotH

        if (captureLensNativeFocalMm != null) {
            val cropFactor = (captureLensNativeFocalMm / captureFocalLength).coerceIn(0f, 1f)
            if (cropFactor < 0.99f) {
                val cropW = (curW * cropFactor).toInt().coerceAtLeast(1)
                val cropH = (curH * cropFactor).toInt().coerceAtLeast(1)
                curX = (curW - cropW) / 2; curY = (curH - cropH) / 2
                curW = cropW; curH = cropH
            }
        }

        // The aspect-ratio setting is expressed in portrait terms
        // (heightToWidth > 1, e.g. 4:3 portrait). A landscape capture
        // (rotated dims wider than tall) must be cropped toward the
        // LANDSCAPE equivalent of the chosen ratio — otherwise a photo
        // taken with the phone held sideways gets force-cropped into a
        // portrait frame and the saved picture is never landscape.
        val arTargetRatio = if (rotW > rotH) {
            currentAspectRatioMultiplier
        } else {
            1f / currentAspectRatioMultiplier
        }
        val arActualRatio = curW.toFloat() / curH.toFloat()
        if (kotlin.math.abs(arActualRatio - arTargetRatio) >= 0.02f) {
            if (arActualRatio > arTargetRatio) {
                val targetW = (curH * arTargetRatio).toInt().coerceIn(1, curW)
                curX += (curW - targetW) / 2; curW = targetW
            } else {
                val targetH = (curW / arTargetRatio).toInt().coerceIn(1, curH)
                curY += (curH - targetH) / 2; curH = targetH
            }
        }

        if (captureLensNativeFocalMm == null && boxWidthFraction < 0.99f) {
            val wScreen = screenWidth; val hScreen = screenHeight
            val arW = curW.toFloat(); val arH = curH.toFloat()
            val scale = kotlin.math.max(wScreen / arW, hScreen / arH)
            val wVisible = wScreen / scale; val hVisible = hScreen / scale
            val xVisibleStart = (arW - wVisible) / 2f; val yVisibleStart = (arH - hVisible) / 2f
            val wBox = wScreen * boxWidthFraction; val hBox = wBox * currentAspectRatioMultiplier
            val xBox = (wScreen - wBox) / 2f; val yBox = (hScreen - hBox) / 2f
            val xCrop = (xVisibleStart + (xBox / wScreen) * wVisible).toInt().coerceIn(0, curW - 1)
            val yCrop = (yVisibleStart + (yBox / hScreen) * hVisible).toInt().coerceIn(0, curH - 1)
            val wCrop = ((wBox / wScreen) * wVisible).toInt().coerceIn(1, curW - xCrop)
            val hCrop = ((hBox / hScreen) * hVisible).toInt().coerceIn(1, curH - yCrop)
            curX += xCrop; curY += yCrop; curW = wCrop; curH = hCrop
        }

        val cropArea = curW.toLong() * curH.toLong()
        val fullArea = rotW.toLong() * rotH.toLong()

        // Pick a decode sample size that fits the heap, starting from the
        // user's output-resolution preference. A 50 MP sensor with
        // inSampleSize = 2 still decodes 12.5 MP: 50 MB of Bitmap pixels plus
        // two 50 MB arrays inside applyRetroFilter, which exhausted a low-RAM
        // phone's heap mid-capture (OutOfMemoryError allocating the
        // soft-focus snapshot). Each raise of the sample size quarters the
        // decoded pixel count, so raise it until the frame fits the budget.
        val decodedBasePixels = if (cropArea < fullArea * 9 / 10) {
            curW.toLong() * curH.toLong()
        } else {
            fullArea
        }
        val maxDecodePixels = (Runtime.getRuntime().maxMemory() / DECODE_HEAP_DIVISOR)
            .coerceAtLeast(MIN_DECODE_PIXELS)
        var sampleSize = _outputResolution.value.inSampleSize
        while (decodedBasePixels / (sampleSize.toLong() * sampleSize) > maxDecodePixels) {
            sampleSize *= 2
        }

        var finalBitmap: Bitmap
        if (cropArea < fullArea * 9 / 10) {
            // Display-space crop → source-space region: the decoder wants the
            // rect in the image's stored (unrotated) coordinates. All eight
            // EXIF orientations map here — the previous inline `when` handled
            // only the three rotations, so flip-tagged JPEGs were cropped in
            // the wrong corner. See CropRectCalculator for the derivations.
            val (srcL, srcT, srcR, srcB) = CropRectCalculator.sourceRect(
                exifOrientation = exifOrientation,
                cropX = curX,
                cropY = curY,
                cropW = curW,
                cropH = curH,
                sourceWidth = origW,
                sourceHeight = origH
            )
            // BitmapRegionDecoder.newInstance(String) is API 31+, but the
            // project's minSdk is 29. The 2-arg `newInstance(String, Boolean)`
            // overload is deprecated but available on all API levels, so we
            // use it with `inInputShareable = false` (non-shared / safer) and
            // suppress the deprecation lint. The modern 1-arg form is otherwise
            // byte-for-byte equivalent (it internally calls this same path).
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(rawFile.absolutePath, false)
            // Pass the effective sample size (the user's output-resolution
            // preference, raised by the heap cap above) into the region
            // decoder so this crop-region branch honours the 0.8 MP / 3 MP /
            // full choice just like the BitmapFactory path below does. The
            // decoder scales the cropped rect on decode (no need to allocate
            // and then downscale a full sensor resolution bitmap) so the
            // saved JPEG matches the requested size. Per
            // BitmapRegionDecoder's contract, `Rect` stays in original
            // unscaled coordinates, which matches the `origW`/`origH`
            // math above.
            val regionOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
            }
            val regionBitmap = decoder.decodeRegion(Rect(srcL, srcT, srcR, srcB), regionOpts)
            decoder.recycle()

            val matrix = orientationMatrix(exifOrientation)
            if (_isFrontCamera.value) matrix.postScale(-1f, 1f)

            finalBitmap = if (matrix.isIdentity) regionBitmap
            else {
                val rotated = Bitmap.createBitmap(regionBitmap, 0, 0, regionBitmap.width, regionBitmap.height, matrix, true)
                if (rotated !== regionBitmap) regionBitmap.recycle()
                rotated
            }
        } else {
            // Honour the user's output resolution preference (raised by the
            // heap cap above) so this no-crop branch decodes at full sensor
            // resolution (inSampleSize = 1), half resolution on each axis
            // (inSampleSize = 2 → ~3 MP), or quarter resolution
            // (inSampleSize = 4 → ~0.8 MP, soft digicam). The retro
            // film-style output forgives the small loss of fine
            // detail (the filter character — grain, tonal
            // compression, colour tint — already hides it) but this
            // single change cuts applyRetroFilter's pixel-loop work
            // ~4× and the JPEG encode + save by a similar factor,
            // dropping the full-quality post-capture path (the only
            // path without explicit zoom-box cropping) from ~3-4 s
            // to < 1 s on mid-range hardware.
            val originalBitmap = BitmapFactory.decodeFile(rawFile.absolutePath,
                BitmapFactory.Options().apply {
                    inMutable = true
                    inSampleSize = sampleSize
                }) ?: return

            val matrix = orientationMatrix(exifOrientation)
            if (_isFrontCamera.value) matrix.postScale(-1f, 1f)

            val normalizedBitmap = try {
                if (matrix.isIdentity) originalBitmap
                else Bitmap.createBitmap(originalBitmap, 0, 0, originalBitmap.width, originalBitmap.height, matrix, true)
            } catch (e: Exception) { originalBitmap }
            if (normalizedBitmap !== originalBitmap) originalBitmap.recycle()

            // The rect above is in full-resolution display coordinates, but
            // this branch decodes scaled by inSampleSize (the 3 MP / 0.8 MP
            // output settings): re-map it into the decoded bitmap's space
            // before cropping. Unscaled coordinates made createBitmap throw
            // ("x + width must be <= bitmap.width()") and the catch below
            // silently fell back to an UNcropped photo — the crop was lost
            // exactly when the user chose a smaller output resolution.
            val (dcX, dcY, dcW, dcH) = CropRectCalculator.toDecodedSpace(
                cropX = curX,
                cropY = curY,
                cropW = curW,
                cropH = curH,
                fullWidth = rotW,
                fullHeight = rotH,
                decodedWidth = normalizedBitmap.width,
                decodedHeight = normalizedBitmap.height
            )
            finalBitmap = try {
                Bitmap.createBitmap(normalizedBitmap, dcX, dcY, dcW, dcH)
            } catch (e: Exception) {
                Log.e("CameraViewModel", "Error in final crop", e)
                normalizedBitmap
            }
            if (finalBitmap !== normalizedBitmap) normalizedBitmap.recycle()
        }

        val lookId = _activeLookId.value
        // One shared snapshot drives both the live preview and the
        // post-capture filter, so the saved JPEG can never drift from
        // what the viewfinder showed. The registry prefers a JSON
        // profile over the enum when one is bundled; the bundled
        // profile mirrors the enum so output is unchanged today.
        val renderParams = cameraProfileRegistry.renderParamsFor(
            lookId,
            temperature = _temperature.value,
            tint = _tint.value,
            exposure = _exposure.value
        ) ?: cameraProfileRegistry.renderParamsFor(
            FilmPreset.NORMAL,
            temperature = _temperature.value,
            tint = _tint.value,
            exposure = _exposure.value
        )
        val currentLut = loadLut(context, lookId)
        if (currentLut != null || renderParams.needsProcessing) {
            // Fresh organic grain per shutter press: the seed re-keys
            // the grain field on both back-ends so consecutive shots
            // never repeat the same speckle. Bounded to MAX_GRAIN_SEED
            // (see RetroFilter.kt): the GPU receives it as a float and
            // larger values would tile into visible blocks. The live
            // preview stays on seed 0 for a stable viewfinder.
            val grainSeed = kotlin.random.Random.nextInt(0, eu.indukto.zoombox.color.MAX_GRAIN_SEED)
            // A memory failure while grading is recoverable: applyRetroFilter
            // writes pixels back only after every pass succeeds, so the frame
            // is still intact. Halve the working bitmap and try again instead
            // of letting an OutOfMemoryError kill the capture. The GPU path's
            // "null on failure" contract stays intact; any OOM it throws lands
            // in the same retry below.
            var graded: Bitmap? = null
            var retries = 0
            while (graded == null) {
                try {
                    // The decode/orient/crop steps hand back immutable
                    // bitmaps. applyRetroFilter needs a mutable receiver and
                    // would otherwise allocate a second full-frame copy that
                    // stays alive beside the source for the whole pass —
                    // adding 4 bytes per pixel at the exact moment the two
                    // IntArrays are allocated. Convert once up front and
                    // recycle the immutable frame first so grading runs in
                    // place with one bitmap.
                    if (!finalBitmap.isMutable) {
                        val mutable = finalBitmap.copy(
                            finalBitmap.config ?: Bitmap.Config.ARGB_8888,
                            true
                        )
                        finalBitmap.recycle()
                        finalBitmap = mutable
                    }
                    val gpu = if (USE_GPU_CAPTURE) {
                        // GPU still capture with a CPU fallback.
                        // GpuCaptureProcessor returns null on any EGL/shader
                        // failure, in which case the well-tested CPU pipeline
                        // below still produces the saved JPEG.
                        try {
                            gpuCaptureProcessor.process(
                                finalBitmap,
                                renderParams,
                                lut = currentLut,
                                grainSeed = grainSeed
                            )
                        } catch (e: Exception) {
                            Log.e("CameraViewModel", "GPU capture threw; using CPU filter", e)
                            null
                        }
                    } else {
                        null
                    }
                    graded = gpu ?: finalBitmap.applyRetroFilter(
                        renderParams,
                        lut = currentLut,
                        grainSeed = grainSeed
                    )
                } catch (oom: OutOfMemoryError) {
                    val w = finalBitmap.width
                    val h = finalBitmap.height
                    Log.e("CameraViewModel", "Grading ran out of memory at ${w}x$h", oom)
                    if (retries >= MAX_GRADE_OOM_RETRIES || minOf(w, h) <= MIN_GRADE_RETRY_EDGE_PX) {
                        throw oom
                    }
                    retries++
                    val downW = (w / 2).coerceAtLeast(1)
                    val downH = (h / 2).coerceAtLeast(1)
                    val downscaled = Bitmap.createScaledBitmap(finalBitmap, downW, downH, true)
                    if (downscaled !== finalBitmap) {
                        finalBitmap.recycle()
                        finalBitmap = downscaled
                    }
                }
            }
            if (graded !== finalBitmap) {
                finalBitmap.recycle()
                finalBitmap = graded
            }
        }

        // Double exposure runs on the graded frame, not the raw one:
        // the ghost has to carry the same look as the current shot or
        // the two "exposures" would disagree on contrast, grain and
        // white balance, which reads as a compositing bug rather than
        // as a film effect. Applied before the gallery-frame bake so
        // the frame is drawn once over the finished picture.
        if (_doubleExposureActive.value) {
            val exposed = finalBitmap.applyDoubleExposure()
            if (exposed == null) {
                // First frame of a double-exposure sequence: retained
                // as the blend ghost only, so neither it nor any
                // gallery entry is saved. Drop the working bitmap and
                // the temp capture file; the caller's finally still
                // releases the shutter state.
                try { finalBitmap.recycle() } catch (_: Exception) {}
                try { rawFile.delete() } catch (_: Exception) {}
                return
            }
            if (exposed !== finalBitmap) {
                finalBitmap.recycle()
                finalBitmap = exposed
            }
        }

        // When the Photo Frame setting is on, bake the film-card frame
        // into the saved JPEG itself so the frame travels with the file
        // (visible in every gallery app), not just the in-app viewer.
        val framedBitmap = if (_showGalleryFrame.value) {
            bakeGalleryFrame(
                photo = finalBitmap,
                focalLength = captureFocalLength,
                exposureTime = originalExposureTime,
                iso = originalIso
            )
        } else {
            finalBitmap
        }
        if (framedBitmap !== finalBitmap) finalBitmap.recycle()

        FileOutputStream(rawFile).use { out -> framedBitmap.compress(Bitmap.CompressFormat.JPEG, 97, out) }
        framedBitmap.recycle()

        val focalDir = rawFile.parentFile
        val focalName = rawFile.nameWithoutExtension
        val focalExt = rawFile.extension
        val newName = "${focalName}_${captureFocalLength}mm.$focalExt"
        val renamedFile = File(focalDir, newName)
        rawFile.renameTo(renamedFile)

        try {
            val exifOut = ExifInterface(renamedFile.absolutePath)
            if (originalExposureTime > 0.0) { exifOut.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, originalExposureTime.toString()) }
            if (originalIso > 0) { exifOut.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, originalIso.toString()) }
            exifOut.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${captureFocalLength}.0")
            // The pixels were already rotated upright by the matrix pass
            // above (EXIF rotation applied to the decoded bitmap before
            // re-encoding), so the saved file is tagged NORMAL. Baking
            // the rotation into the pixels + tagging NORMAL is what keeps
            // the photo upright in external gallery apps and viewers.
            exifOut.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            exifOut.saveAttributes()
        } catch (e: Exception) { Log.e("CameraViewModel", "Error writing EXIF", e) }

        photoStore.saveJpeg(renamedFile)
        loadPhotos(context)
}

    fun deletePhoto(context: Context, file: File) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val wasSelected = _selectedPhoto.value == file
                // Position of the deleted photo in the (newest-first) gallery,
                // captured BEFORE the file disappears so the auto-advance below
                // can land on the photo that fills the deleted slot — the same
                // one the user would have reached by scrolling farther down the
                // filmstrip. -1 is a sentinel meaning "file isn't currently
                // tracked" (e.g. out-of-band deletion); we handle that branch
                // explicitly below instead of coercing it to 0 (which would
                // silently jump the user to the newest photo).
                val insertionIndex = if (wasSelected) {
                    _capturedPhotos.value.indexOf(file)
                } else -1

                // File deletion (public copy + app-private mirror) plus
                // MediaStore row removal plus the gallery re-scan all live in
                // PhotoStore; the ViewModel keeps only the selection
                // choreography below. The re-scan is synchronous here (not
                // loadPhotos()) so _capturedPhotos is fresh by the time we
                // make the auto-advance decision.
                val refreshed = photoStore.deleteAndRefresh(
                    file,
                    skipOrphanCleanup = _isCapturing.value
                )
                _capturedPhotos.value = refreshed

                // Stay-in-gallery: deleting shouldn't kick the user out of the
                // photo viewer. Same-slot — next photo in filmstrip order
                // (chronologically older since the list is newest-first);
                // tail-stepping — when the deleted photo was the very last
                // entry; sentinel fallback — pick any photo to keep the
                // gallery open if the deleted file wasn't tracked anymore;
                // only close the viewer when there is literally nothing
                // left to show.
                if (wasSelected) {
                    _selectedPhoto.value = when {
                        insertionIndex in refreshed.indices -> refreshed[insertionIndex]
                        refreshed.isNotEmpty() -> refreshed.last()
                        else -> null
                    }
                }
            } catch (e: Exception) { Log.e("CameraViewModel", "Error deleting photo", e) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        gpuCaptureProcessor.release()
        // The retained double-exposure ghost is native memory this ViewModel
        // owns outright; nothing else can reach it once the VM is gone.
        try { doubleExposureGhost?.takeIf { !it.isRecycled }?.recycle() } catch (_: Exception) {}
        doubleExposureGhost = null
        _doubleExposurePreview.value = null
        try { orientationListener?.disable() } catch (_: Exception) {}
        try { shutterSound?.release() } catch (_: Exception) {}
        // Unregister the MediaStore observer we set up in init. Without this
        // the observer (which captures `viewModelScope` via the onChange
        // lambda) would leak past the ViewModel lifetime and the
        // ContentResolver would hold a phantom reference until process death.
        // ContentResolver.unregisterContentObserver throws
        // IllegalArgumentException if the observer isn't currently registered
        // (e.g. registration failed in init), so wrap defensively.
        mediaStoreObserver?.let {
            try { getApplication<Application>().contentResolver.unregisterContentObserver(it) }
            catch (_: Exception) {}
            mediaStoreObserver = null
        }
    }
}

/**
 * The display-space transform for an EXIF orientation tag, shared by both
 * decode branches so a flip-tagged JPEG is rotated/mirrored identically
 * whether it was region-decoded or fully decoded. The decomposition lives in
 * [CropRectCalculator.orientationOps] (unit-tested); this only lifts it into
 * an [Matrix].
 */
private fun orientationMatrix(exifOrientation: Int): Matrix {
    val ops = CropRectCalculator.orientationOps(exifOrientation)
    return Matrix().apply {
        if (ops.rotateCwDegrees != 0) postRotate(ops.rotateCwDegrees.toFloat())
        if (ops.mirrorXAfterRotate) postScale(-1f, 1f)
    }
}
