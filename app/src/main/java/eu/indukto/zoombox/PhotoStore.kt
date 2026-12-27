package eu.indukto.zoombox

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Owns the on-disk + MediaStore side of the gallery: scanning the two capture
 * locations (app-private working copies and the public Pictures/ZoomBoxCamera
 * mirror), saving JPEG/DNG via MediaStore, deleting files + their MediaStore
 * rows, and reading EXIF metadata.
 *
 * Pure mechanics — no ViewModel state. The ViewModel keeps the state-flow
 * choreography (which photo is selected, auto-advance after delete) and
 * delegates all file/MediaStore work here.
 */
class PhotoStore(private val context: Context) {

    companion object {
        const val APP_FOLDER_NAME = "ZoomBoxCamera"
        const val RAW_FOLDER_NAME = "RAW"
        const val PUBLIC_FOLDER_DISPLAY_PATH = "Pictures/ZoomBoxCamera"
        private const val TAG = "PhotoStore"
    }

    fun hasStoragePermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    /** Best-effort creation for devices where direct public-folder access is permitted. */
    fun ensureAppFolder(): File? = runCatching {
        @Suppress("DEPRECATION")
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val appFolder = File(pictures, APP_FOLDER_NAME)
        val rawFolder = File(appFolder, RAW_FOLDER_NAME)
        if (!appFolder.exists()) appFolder.mkdirs()
        if (!rawFolder.exists()) rawFolder.mkdirs()
        appFolder.takeIf { it.exists() }
    }.getOrNull()

    private fun privateDir(): File? =
        context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)

    private fun isOurPhoto(file: File): Boolean =
        file.isFile && file.extension.lowercase() in listOf("jpg", "jpeg", "dng")

    /**
     * Synchronous gallery scan, newest-first (index 0 = most recent capture).
     * [skipOrphanCleanup] should be true while a capture is in flight: the
     * working copy is on disk before its MediaStore row exists, and the
     * orphan pass would otherwise race-delete the photo being taken.
     */
    fun listPhotos(skipOrphanCleanup: Boolean = false): List<File> {
        // Two locations hold our captures:
        //   1. App-private: getExternalFilesDir(DIRECTORY_PICTURES) — working
        //      copies written straight from the capture pipeline. File.listFiles
        //      works fine here because we own the directory and it lives
        //      inside our scope (`/sdcard/Android/data/<package>/files/...`).
        //   2. Public-shared MediaStore mirror: Pictures/ZoomBoxCamera/ (plus
        //      any subfolders, including the RAW/ tree). MediaStore is the only
        //      way to reach this tree on Android 10+ scoped storage, and we query
        //      it with no media permission at all, so it yields exactly the rows
        //      this install created (implicit app-uid ownership). Rows written by
        //      an earlier install belong to the previous UID and stay invisible.
        if (hasStoragePermission()) ensureAppFolder()
        val publicFiles = listPublicPhotosViaMediaStore()
        // Drop orphan app-private cache mirrors whose MediaStore row has gone
        // away (external delete via file manager, sideload via ADB, etc.).
        // Without this pass, distinctBy-{name} below would resurrect those
        // names from the private mirror after the corresponding public file
        // disappears — the gallery would keep showing photos the user just
        // removed from /sdcard/Pictures/ZoomBoxCamera/.
        //
        // A FAILED public query (null) is unknown state, NOT an empty gallery:
        // the cleanup pass must never run against it, or one transient
        // MediaProvider hiccup turns every private working copy into an
        // "orphan" and the pass mass-deletes the user's photos.
        // Without read access MediaStore hides rows from prior installs and other UIDs, so its restricted
        // view could wrongly mark private working copies as orphans.
        if (!skipOrphanCleanup && publicFiles != null && hasStoragePermission()) {
            cleanupOrphanPrivateFiles(publicFiles.map { it.name }.toSet())
        }
        val privateFiles = privateDir()?.listFiles(::isOurPhoto)?.toList() ?: emptyList()

        // Public first, then private — distinctBy { it.name } keeps the
        // public entry when both copies exist, so the file we hand to
        // deletePhoto() is the canonical (reinstall-survived) path. On a
        // failed public query only the private copies are listable, which is
        // the correct degraded view: same names, same photos.
        return ((publicFiles ?: emptyList()) + privateFiles)
            .distinctBy { it.name }
            .sortedByDescending { it.lastModified() }
    }

    /** Inserts [file] into the public gallery as a JPEG under Pictures/ZoomBoxCamera. */
    fun saveJpeg(file: File) {
        ensureAppFolder()
        var uri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.IS_PENDING, 1)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$APP_FOLDER_NAME")
            }
            val resolver = context.contentResolver
            val contentUri =
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            uri = resolver.insert(contentUri, values) ?: return
            val out = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("MediaStore opened no stream for $uri")
            out.use { o -> file.inputStream().use { `in` -> `in`.copyTo(o) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Error saving to gallery", e)
            removeFailedRow(uri)
        }
    }

    /**
     * Inserts [file] into MediaStore under Pictures/ZoomBoxCamera/RAW. RAW files
     * are kept separate from JPEGs both by extension and by subfolder so the
     * retro-roll filmstrip (which decodes JPEGs) isn't polluted.
     */
    fun saveDng(file: File) {
        ensureAppFolder()
        var uri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.IS_PENDING, 1)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$APP_FOLDER_NAME/$RAW_FOLDER_NAME")
            }
            val resolver = context.contentResolver
            val contentUri =
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            uri = resolver.insert(contentUri, values) ?: return
            val out = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("MediaStore opened no stream for $uri")
            out.use { o -> file.inputStream().use { `in` -> `in`.copyTo(o) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Error saving DNG to gallery", e)
            removeFailedRow(uri)
        }
    }

    /**
     * Removes a half-written row after a failed save. Without this the row
     * stays IS_PENDING=1 forever: an invisible zombie in MediaStore that no
     * query of ours ever surfaces and no cleanup ever reaches.
     */
    private fun removeFailedRow(uri: Uri?) {
        if (uri == null) return
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Error removing failed save row", e)
        }
    }

    /**
     * Deletes [file] everywhere (the public copy handed in, its same-name
     * app-private mirror, and the MediaStore rows so other gallery apps see
     * the removal) and returns the refreshed gallery list, newest-first.
     * [skipOrphanCleanup] mirrors [listPhotos].
     */
    fun deleteAndRefresh(file: File, skipOrphanCleanup: Boolean = false): List<File> {
        // The file passed in is whichever copy listPhotos surfaced (public
        // takes precedence). There may still be a same-name mirror in the
        // app-private dir — delete that too so a subsequent startup scan
        // doesn't re-surface it as a duplicate after the public copy was
        // removed.
        val privateMirror = privateDir()?.let { File(it, file.name) }
        listOfNotNull(file, privateMirror).distinct().forEach { candidate ->
            if (candidate.exists()) candidate.delete()
        }

        // Remove the MediaStore row we created in saveJpeg / saveDng so the
        // deletion propagates to OTHER gallery apps (Google Photos, Files
        // app, OEM gallery, etc.) instead of only cleaning up our own file
        // system copy. Without this, the vice-versa half of the
        // gallery-sync contract — "delete from in-app gallery" → "delete
        // from system gallery" — is broken; other apps keep showing the
        // photo until their next background scan re-detects the missing
        // file on disk (often hours later).
        deleteMediaStoreRow(file)

        return listPhotos(skipOrphanCleanup = skipOrphanCleanup)
    }

    /**
     * Batch variant of [deleteAndRefresh]: deletes every file (each public
     * copy + its app-private mirror + MediaStore rows) and rescans exactly
     * once, so multi-select deletes don't pay N full rescans.
     */
    fun deleteManyAndRefresh(files: Collection<File>, skipOrphanCleanup: Boolean = false): List<File> {
        files.forEach { file ->
            val privateMirror = privateDir()?.let { File(it, file.name) }
            listOfNotNull(file, privateMirror).distinct().forEach { candidate ->
                if (candidate.exists()) candidate.delete()
            }
            deleteMediaStoreRow(file)
        }
        return listPhotos(skipOrphanCleanup = skipOrphanCleanup)
    }

    /**
     * Restores a previously deleted photo from raw bytes (delete-undo).
     * Writes into the app-private working dir under the original [fileName]
     * and re-inserts the public MediaStore mirror, mirroring the capture
     * save path. Returns the restored File, or null on failure.
     */
    fun restoreBytes(fileName: String, bytes: ByteArray, isDng: Boolean): File? {
        return try {
            val dir = privateDir() ?: return null
            val target = File(dir, fileName)
            target.writeBytes(bytes)
            if (isDng) saveDng(target) else saveJpeg(target)
            target
        } catch (e: Exception) { Log.e(TAG, "Error restoring photo", e); null }
    }

    /** Reads [file]'s EXIF into display-ready [ExifData] labels. */
    fun readExif(file: File): ExifData {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val exposureTime = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            val shutterSpeed = if (exposureTime > 0.0) {
                if (exposureTime < 1.0) { val denom = kotlin.math.round(1.0 / exposureTime).toInt(); "1/${denom}s" }
                else { "${kotlin.math.round(exposureTime).toInt()}s" }
            } else "--"
            val isoRaw = exif.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
            val iso = if (isoRaw > 0) "ISO $isoRaw" else "--"
            val orientationTag = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val orientation = when (orientationTag) {
                ExifInterface.ORIENTATION_ROTATE_90 -> "90°"
                ExifInterface.ORIENTATION_ROTATE_180 -> "180°"
                ExifInterface.ORIENTATION_ROTATE_270 -> "270°"
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> "Mirrored H"
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> "Mirrored V"
                ExifInterface.ORIENTATION_TRANSPOSE -> "90° Mirrored"
                ExifInterface.ORIENTATION_TRANSVERSE -> "270° Mirrored"
                else -> "--"
            }
            val name = file.nameWithoutExtension
            val focalMatch = Regex("""_(\d+)mm$""").find(name)
            val focalLength = focalMatch?.groupValues?.get(1)?.let { "${it}mm" } ?: "--"
            ExifData(focalLength = focalLength, shutterSpeed = shutterSpeed, iso = iso, orientation = orientation)
        } catch (e: Exception) { Log.e(TAG, "Error reading EXIF", e); ExifData() }
    }

    /**
     * Delete app-private cache mirrors whose MediaStore row is no longer
     * present, so external deletes (file manager, MTP, Google Photos) are
     * reflected in the in-app gallery even though the app-private copy is
     * technically still on disk.
     *
     * The capture pipeline writes each photo to BOTH places
     * (`getExternalFilesDir(DIRECTORY_PICTURES)/...` for the working copy and
     * `Pictures/ZoomBoxCamera/...` via `MediaStore.insert` for the public
     * mirror). If the user removes the public side, the working copy
     * lingers and `listPhotos`'s distinctBy-{name} pass falls back to it,
     * re-surfacing the supposedly-deleted photo. This pass makes the
     * external delete two-sided by also trashing the cache mirror.
     *
     * Done as a single bulk MediaStore query rather than one round-trip per
     * private file: even on a heavily-used device a few hundred files would
     * mean hundreds of binder calls, vs. one. We also scope the bulk probe to
     * our own folder so a name collision with an unrelated MediaStore row
     * (some other app's `IMG_20240301_120000.jpg` for instance) can't fool
     * us into keeping a true orphan.
     *
     * Mid-capture safety: callers should skip this pass while a capture is in
     * flight; between the working-copy rename and the MediaStore.insert call
     * a file legitimately has no row yet, and we'd race-delete it.
     */
    private fun cleanupOrphanPrivateFiles(publicFileNames: Set<String>) {
        val privateDir = privateDir() ?: return
        val candidateFiles = privateDir.listFiles()?.filter { f ->
            f.isFile && f.extension.lowercase() in listOf("jpg", "jpeg", "dng")
        } ?: return

        // Candidates that aren't already covered by the public set need a
        // MediaStore probe. Same slash-anchored scope as listPublicPhotos…
        // so we don't accidentally accept a name that already exists
        // somewhere else on the device.
        val orphanCandidates = candidateFiles.filter { it.name !in publicFileNames }
        if (orphanCandidates.isEmpty()) return

        val resolver = context.contentResolver
        val imageUri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val folderBase = Environment.DIRECTORY_PICTURES.lowercase()
        // Slash-anchored: = (bare or trailing-slash root) + LIKE "ZoomBoxCamera/%"
        // Mirrors listPublicPhotosViaMediaStore so probe-cached rows match the
        // same population the public query uses.
        val selectionArgs = mutableListOf<String>()
        val selection = buildString {
            append(MediaStore.Images.Media.DISPLAY_NAME).append(" IN (")
            repeat(orphanCandidates.size) { idx ->
                if (idx > 0) append(", ")
                append("?")
                selectionArgs += orphanCandidates[idx].name
            }
            append(") AND (")
            // 'Pictures/zoomboxcamera'
            append("LOWER(").append(MediaStore.Images.Media.RELATIVE_PATH).append(") = ?")
            selectionArgs += "$folderBase/${APP_FOLDER_NAME.lowercase()}"
            append(" OR ")
            // 'Pictures/zoomboxcamera/'
            append("LOWER(").append(MediaStore.Images.Media.RELATIVE_PATH).append(") = ?")
            selectionArgs += "$folderBase/${APP_FOLDER_NAME.lowercase()}/"
            append(" OR ")
            // 'Pictures/zoomboxcamera/...'
            append("LOWER(").append(MediaStore.Images.Media.RELATIVE_PATH).append(") LIKE ?")
            selectionArgs += "$folderBase/${APP_FOLDER_NAME.lowercase()}/%"
            append(")")
        }

        // Probe once: collect all display names that have a row under our
        // folder. Anything not in this set is an orphan.
        //
        // Null means the probe FAILED (exception or null cursor). That is
        // unknown state, and unknown must never be read as "no rows": the old
        // `?: emptySet()` fallback deleted every candidate whenever the
        // provider hiccuped — a photo-deletion bug dressed up as cleanup.
        val protectedNames: Set<String>? = runCatching {
            resolver.query(
                imageUri,
                arrayOf(MediaStore.Images.Media.DISPLAY_NAME),
                selection,
                selectionArgs.toTypedArray(),
                null
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                buildSet {
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) add(name)
                    }
                }
            }
        }.getOrNull()
        if (protectedNames == null) {
            Log.w(TAG, "Orphan probe failed; skipping cleanup (unknown state)")
            return
        }

        var deletedCount = 0
        for (f in orphanCandidates) {
            if (f.name in protectedNames) continue
            val deleted = runCatching { f.delete() }.getOrDefault(false)
            if (deleted) deletedCount++
        }
        if (deletedCount > 0) {
            Log.i(TAG, "Cleaned up $deletedCount orphan private file(s)")
        }
    }

    /**
     * Query MediaStore for every image in (and under) `Pictures/ZoomBoxCamera/`
     * and project the result back into `File` objects so the rest of the
     * capture/delete pipeline keeps working with `File` references unchanged.
     *
     * Why MediaStore instead of `File.listFiles()` on the public tree:
     *   - On Android 10+ scoped storage, `File.listFiles()` returns null/empty
     *     on `/sdcard/Pictures/...` without MANAGE_EXTERNAL_STORAGE or a media
     *     read permission, so the public tree cannot be listed directly.
     *   - MediaStore queries do work for the rows this install inserted, even
     *     with no media permission, because MediaStore.insert makes us the
     *     owner. That is exactly why the app requests no photo-library
     *     permission. Rows owned by another app — including rows from a
     *     previous install, whose UID no longer matches ours — are deliberately
     *     not returned, which is the scoped-storage behaviour Google Play
     *     expects from a camera that manages its own captures.
     *
     * RELATIVE_PATH matching uses slash-anchored equality + LIKE so we cover
     * every vendor normalizer without over-matching sibling folders:
     *   - "Pictures/ZoomBoxCamera"        (= exact match for non-slash form)
     *   - "Pictures/ZoomBoxCamera/"       (= exact match for AOSP normalised form)
     *   - "Pictures/ZoomBoxCamera/RAW/"   (LIKE prefix for subfolders)
     *   - any future subfolder the user might create (LIKE prefix)
     * Importantly we reject similarly-named sibling folders like
     * "Pictures/ZoomBoxCameraBackup/" or "Pictures/ZoomBoxCamera2/" because
     * the LIKE pattern is anchored with the trailing slash instead of a bare
     * `%` — otherwise those folders would also appear in the gallery.
     * IS_PENDING = 0 filters out half-written rows that the capture pipeline
     * hasn't finished copying yet — without this the gallery can briefly show
     * a thumbnail pointing at a file that's still being flushed to disk.
     *
     * Returns **null** when the provider could not be queried (exception or
     * null cursor): that is UNKNOWN state and must never be collapsed into
     * an empty list. Callers distinguish "no photos" from "couldn't look" so
     * the orphan-cleanup pass never deletes on uncertainty.
     */
    private fun listPublicPhotosViaMediaStore(): List<File>? {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            @Suppress("DEPRECATION") MediaStore.Images.Media.DATA,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH
        )
        // IS_PENDING = 0 keeps in-flight writes out of the gallery.
        // MIME_TYPE filter narrows to JPEG/DNG so we don't accidentally pick up
        // any other image format a vendor MediaProvider stuffs under our folder.
        // RELATIVE_PATH matching is slash-anchored: '=' fixes the bare root
        // (some vendors keep "Pictures/ZoomBoxCamera" with no trailing slash;
        // AOSP inserts "Pictures/ZoomBoxCamera/"); the two LIKE patterns only
        // match true descendants ("ZoomBoxCamera/RAW/…", or any future
        // subfolder like "ZoomBoxCamera/2024/…"). Without the slash anchor a
        // sibling folder such as "Pictures/ZoomBoxCameraBackup/" or
        // "Pictures/ZoomBoxCamera2/" would also satisfy the prefix match and
        // we'd leak foreign images into the gallery.
        val selection = "${MediaStore.Images.Media.IS_PENDING} = 0 " +
            "AND (${MediaStore.Images.Media.MIME_TYPE} = ? " +
                 "OR ${MediaStore.Images.Media.MIME_TYPE} = ?) " +
            "AND (LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) = ? " +
                 "OR LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) LIKE ? " +
                 "OR LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) LIKE ?)"
        val args = arrayOf(
            "image/jpeg", "image/x-adobe-dng",
            "${Environment.DIRECTORY_PICTURES}/$APP_FOLDER_NAME/".lowercase(),
            "${Environment.DIRECTORY_PICTURES}/$APP_FOLDER_NAME".lowercase(),
            "${Environment.DIRECTORY_PICTURES}/$APP_FOLDER_NAME/%".lowercase()
        )
        // DATE_ADDED DESC only PRE-orders the rows: listPhotos re-sorts the
        // merged list by File.lastModified() (which can drift from DATE_ADDED
        // when a user copies files in via MTP), so this is a cheap hint that
        // cuts the sort's work, not the gallery's ordering contract.
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        return runCatching {
            resolver.query(collection, projection, selection, args, sortOrder)?.use { cursor ->
                @Suppress("DEPRECATION")
                val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)
                val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val relativeIdx = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                val result = mutableListOf<File>()
                while (cursor.moveToNext()) {
                    @Suppress("DEPRECATION")
                    val dataPath = cursor.getString(dataIdx)
                    if (!dataPath.isNullOrBlank()) {
                        val f = File(dataPath)
                        // Skip rows whose on-disk file is gone — MediaStore rows
                        // can outlive the actual file during a half-completed delete;
                        // listing them in the gallery would dereference to nothing.
                        if (f.exists()) result.add(f)
                        continue
                    }
                    // Scoped-storage fallback: DATA is deprecated and may come
                    // back null even for our own rows. Rebuild the public path
                    // from RELATIVE_PATH + DISPLAY_NAME so those rows still
                    // resolve to the canonical reinstall-surviving file.
                    val fallback = publicFileFallback(
                        cursor.getString(nameIdx),
                        if (relativeIdx >= 0) cursor.getString(relativeIdx) else null
                    )
                    if (fallback != null && fallback.exists()) result.add(fallback)
                }
                result
            }
        }.getOrNull()
    }

    /**
     * Rebuilds `/sdcard/<RELATIVE_PATH>/<DISPLAY_NAME>` when the deprecated
     * DATA column is null. Returns null when either column is missing or the
     * name tries to escape the folder.
     */
    private fun publicFileFallback(displayName: String?, relativePath: String?): File? {
        if (displayName.isNullOrBlank()) return null
        if (displayName.contains('/') || displayName.contains('\\')) return null
        if (relativePath.isNullOrBlank()) return null
        return try {
            @Suppress("DEPRECATION")
            val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            // RELATIVE_PATH is like `Pictures/ZoomBoxCamera/RAW/`; strip the
            // leading `Pictures/` segment and resolve under the public dir.
            val stripped = relativePath.trim().trim('/').removePrefix(Environment.DIRECTORY_PICTURES).trim('/')
            val base = if (stripped.isEmpty()) pictures else File(pictures, stripped)
            File(base, displayName)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Removes the MediaStore row(s) that correspond to [file] so the deletion
     * propagates to other gallery apps. Min SDK is 29 so we always deal in
     * scoped-storage semantics: the row was inserted by us via
     * MediaStore.Images.Media with a known absolute DATA path.
     *
     * The WHERE clause matches DISPLAY_NAME + DATA for two reasons:
     *   - DISPLAY_NAME alone risks colliding with a same-named JPEG from
     *     another app (e.g. user copies IMG_1234.jpg into another folder);
     *   - RELATIVE_PATH is unreliable as a selection key: saveJpeg writes it
     *     without a trailing slash while saveDng writes
     *     "Pictures/ZoomBoxCamera/RAW/", and the platform MediaProvider
     *     doesn't always normalise the trailing slash on insert, so a
     *     RELATIVE_PATH comparison can fail to match our own freshly-written
     *     rows. DATA is the canonical "this file lives at this absolute
     *     path" column and works for both the JPEG root and the RAW subfolder.
     *
     * Deletion is best-effort: zero rows deleted is fine (file may have been
     * only in the app-private directory and never inserted into the public
     * tree). We log the count so it's traceable but don't surface as an error.
     */
    private fun deleteMediaStoreRow(file: File) {
        try {
            val resolver = context.contentResolver
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            @Suppress("DEPRECATION")
            var rows = resolver.delete(
                collection,
                "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.DATA} = ?",
                arrayOf(file.name, file.absolutePath)
            )
            if (rows == 0) {
                // DATA is reliable on AOSP but is the same deprecated column
                // the list query needs a fallback for; when a vendor
                // normalises it differently the match above misses and the
                // row becomes a ghost in other galleries. Fall back to the
                // name scoped to our own folder tree (same slash-anchored
                // RELATIVE_PATH matching as the probes above), never to a
                // bare name that could hit a foreign row.
                val folderBase = Environment.DIRECTORY_PICTURES.lowercase()
                rows = resolver.delete(
                    collection,
                    "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND (" +
                        "LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) = ? OR " +
                        "LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) = ? OR " +
                        "LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) LIKE ?)",
                    arrayOf(
                        file.name,
                        "$folderBase/${APP_FOLDER_NAME.lowercase()}",
                        "$folderBase/${APP_FOLDER_NAME.lowercase()}/",
                        "$folderBase/${APP_FOLDER_NAME.lowercase()}/%"
                    )
                )
            }
            Log.i(TAG, "Deleted $rows MediaStore row(s) for ${file.name}")
        } catch (e: SecurityException) {
            // RecoverableSecurityException is a SecurityException on API 29+;
            // prior-install rows may no longer be deletable by this app UID.
            // Log + swallow so deleting the local copy never crashes the app.
            Log.e(TAG, "Permission error deleting MediaStore row for ${file.name}", e)
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting MediaStore row for ${file.name}", e)
        }
    }

}

