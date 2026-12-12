# Changelog

Release notes for ZoomBox Camera, newest first. Version numbers match
`versionName` in `app/build.gradle.kts`.

## 1.4 - 2026-12-12

Version 1.4 is versionCode 10. It adds no permissions and keeps the app fully
offline.

### Added

- **Interface style.** The first-run setup and **Settings › Interface style**
  offer the same two styles: **Glass** (blurred glass controls) and **Material**
  (solid color blocks and bold shapes). Two equal tiles show the choice on
  setup, and a segmented row does the same in Settings. The helper line
  describes the active style. The choice applies immediately and is saved on
  device.

### Fixed

- **Setup recovery.** When camera access was denied permanently, the first-run
  screen now offers **Open settings** instead of an enable button that did
  nothing.
- **Setup copy.** The first-run description now says 15 film looks, matching the
  shipped catalog.

## 1.4.1 - 2026-12-12

Version 1.4.1 is versionCode 11. It supersedes 1.4 (versionCode 10), which
was never published. It adds no permissions and keeps the app fully offline.

### Added

- **Vibrance.** A new **Vibrance** slider in the Look editor's Tone section
  lifts muted colors more than strong ones, so greens and skin gain color
  without clipping. It runs in the live viewfinder and in both capture paths,
  and the profile format gains a `vibrance` key. Existing profiles need no
  edits: an absent key means 0.
- **Shutter sound.** **Settings › Shutter sound** turns the camera click on or
  off. It is on by default.

### Changed

- **Default look.** A new install opens on **Standard**, the neutral
  pass-through look, so the first photo is exactly what the sensor saw. Picking
  a film look is now a deliberate choice. An existing selection is never
  rewritten.
- **Lens picker.** Virtual in-sensor-zoom crops no longer appear as extra
  lenses, so a phantom long focal length that routes to the main sensor is
  gone. A real telephoto lens stays in the picker even when it shares a sensor
  size with the ultrawide.

### Fixed

- **Front camera screen flash.** The front camera has no LED, so the screen now
  lights the subject: it turns full white for a moment, raises the screen
  brightness, takes the photo, then restores the brightness. The flash button
  controls it: **On** always flashes, **Off** never flashes, and **Auto**
  flashes when the room is dark.
- **Selfie saving.** Photos from the front camera were not saved. They are
  saved again. RAW capture now applies to the rear camera only.
- **Bottom controls.** 16:9 and 3:2 frames stay clear of the control row, and
  the tutorial arrow follows the same layout.

### Upgrade notes

- Updating from 1.3.6 needs no action. Photos, settings, and saved looks stay
  in place.
- The screen flash needs no permission. It uses the light sensor only when the
  flash is set to **Auto**.

## 1.3.6 - 2026-10-26

Version 1.3.6 is versionCode 7. It adds no permissions and keeps the app fully
offline.

### Added

- **Halation.** A new spatial halation stage spreads a warm red-orange glow
  from bright highlights into neighboring pixels. The Look editor has a
  Halation section with Strength and Radius, and the effect runs in the live
  viewfinder and in both capture paths. The render pass is skipped while
  Strength is 0.
- **LUT strength.** A LUT strength slider in the Tone section scales a bound
  `.cube` table's grade from 0 to 1. The slider appears only when the look has
  a LUT, and the table stays bound at any strength.
- **Grain size.** A new Grain size slider sets the clump size of the grain,
  from fine speckle to coarse emulsion.
- **Camera icons.** Each of the 13 bundled looks has a hand-drawn camera
  silhouette in the picker tile, the preset button, and the swipe toast. Looks
  you create use one neutral fallback icon.

### Changed

- **Grain rendering.** Grain comes from a seeded three-octave value-noise field
  with mid-tone weighting instead of a per-pixel hash. It reads as film
  emulsion rather than digital noise and keeps its apparent size between the
  preview and a capture.
- **Look profile format.** Look JSON files accept `grainSize`,
  `halationStrength`, `halationRadius`, and `lutStrength`. Existing profiles
  need no edits: absent keys use 0.25 grain size, no halation, an 8 px radius
  at 1080p, and full LUT strength.
- **CCD Digicam dust reduced.** Dust drops from 0.20 to 0.10 for a cleaner
  early-digital look.

### Fixed

- **16:9 and 3:2 frames stay clear of the bottom controls.** The 16:9 frame
  letterboxes above the control row instead of growing into the status bar, and
  the 3:2 frame no longer extends under the controls. The tutorial arrow mirrors
  the same layout.

### Upgrade notes

- Updating from 1.3.5 needs no action. Photos, settings, and saved looks stay in
  place.
- Bundled looks have halation off by default. Raise Halation Strength in the
  Look editor to add the glow.
