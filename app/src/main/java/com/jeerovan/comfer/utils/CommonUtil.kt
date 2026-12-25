package com.jeerovan.comfer.utils

import android.app.ActivityOptions
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.datastore.preferences.core.edit
import androidx.documentfile.provider.DocumentFile
import androidx.palette.graphics.Palette
import com.jeerovan.comfer.InstallationWallpaper
import com.jeerovan.comfer.KeyTextObject
import com.jeerovan.comfer.ImageWorkOutcome
import com.jeerovan.comfer.runScheduledImageWork
import com.jeerovan.comfer.wallpaperSchedule
import com.jeerovan.comfer.ImageData
import com.jeerovan.comfer.CloudWallpaperPreload
import com.jeerovan.comfer.spatial.LocalSpatialRepository
import com.jeerovan.comfer.spatial.cloudWallpaperForPath
import com.jeerovan.comfer.spatial.resolveCloudSpatialMetadata
import com.jeerovan.comfer.PreferenceKeys
import com.jeerovan.comfer.PreferenceManager
import com.jeerovan.comfer.R
import com.jeerovan.comfer.dataStore
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.net.ProxySelector
import java.security.MessageDigest
import java.text.Normalizer

private const val MAX_WALLPAPER_DIMENSION = 2048
internal const val MAX_WALLPAPER_SOURCE_BYTES = 25L * 1024L * 1024L
private val wallpaperProcessingDispatcher = Dispatchers.Default.limitedParallelism(1)

internal fun copyStreamWithLimit(
    input: InputStream,
    output: OutputStream,
    maxBytes: Long,
): Boolean {
    require(maxBytes >= 0)
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var totalBytes = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return true
        totalBytes += count
        if (totalBytes > maxBytes) return false
        output.write(buffer, 0, count)
    }
}

data class VibrantTextColorStyle(
    val textColor: Color,
    val shadowColor: Color
)

object CommonUtil {
    fun handleStartActivity(context:Context, intent:Intent?, options: ActivityOptions?){
        if (intent == null) return
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (options != null) {
                context.startActivity(intent, options.toBundle())
            } else {
                context.startActivity(intent)
            }
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.ui_app_not_found, Toast.LENGTH_SHORT).show()
        } catch (e: SecurityException) {
            Toast.makeText(
                context,
                R.string.ui_app_launch_restricted,
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(context, R.string.ui_app_launch_failed, Toast.LENGTH_SHORT).show()
        }
    }
    fun openAppListing(context: Context) {
        val packageName = context.packageName
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, "market://details?id=$packageName".toUri()))
        } catch (_: Exception) {
            openUrl("https://play.google.com/store/apps/details?id=$packageName", context)
        }
    }

    fun openUrl(url: String, context: Context) {
        try {
            val validUrl = if (url.startsWith("http://") || url.startsWith("https://")) url else "http://$url"
            val intent = Intent(Intent.ACTION_VIEW, validUrl.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.ui_no_application_to_open_url, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, R.string.ui_permission_denied_to_open_url, Toast.LENGTH_SHORT).show()
        } catch (_: android.util.AndroidRuntimeException) {
            Toast.makeText(context, R.string.ui_no_application_to_open_url, Toast.LENGTH_SHORT).show()
        }
    }
    fun getUriPath(encodedUri: String?): String? {
        if(encodedUri != null) {
            val decodedUri = URLDecoder.decode(encodedUri, "UTF-8")
            return if (decodedUri.contains(":")) {
                decodedUri.split(":").last()
            } else {
                decodedUri
            }
        } else {
            return null
        }
    }
    suspend fun copyFileFromUri(context: Context, sourceUri: Uri, destinationFile: File): Boolean = withContext(Dispatchers.IO) {
        val copied = try {
            // Open an InputStream from the source URI
            context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                // Open a FileOutputStream to the destination file
                FileOutputStream(destinationFile).use { outputStream ->
                    copyStreamWithLimit(
                        inputStream,
                        outputStream,
                        MAX_WALLPAPER_SOURCE_BYTES,
                    )
                }
            } ?: false
        } catch (e: IOException) {
            Log.e("WallpaperCopy", "Failed to copy local wallpaper", e)
            false
        }
        if (!copied) {
            destinationFile.delete()
        }
        return@withContext copied
    }
    suspend fun getFileNameFromUri(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        var fileName: String? = null
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1) {
                    fileName = it.getString(nameIndex)
                }
            }
        }
        return@withContext fileName
    }
    suspend fun getNextWallpaperImageUri(
        context: Context,
        directoryUri: Uri,
        currentWallpaperUri: Uri?
    ): Uri? = withContext(Dispatchers.IO) {
        // Get a DocumentFile representing the directory from its Uri
        val directory = DocumentFile.fromTreeUri(context, directoryUri)

        // Check if the directory is valid and readable
        if (directory == null || !directory.isDirectory || !directory.canRead()) {
            return@withContext null
        }

        // Define common image file extensions
        val imageExtensions = setOf("jpg", "jpeg", "png", "bmp", "webp")

        // DocumentFile.name queries the provider. Sort a snapshot so each file
        // needs only one name lookup, even in a large or remote folder.
        val images = directory.listFiles().mapNotNull { file ->
            if (!file.isFile) return@mapNotNull null
            val name = file.name ?: return@mapNotNull null
            if (name.substringAfterLast('.').lowercase() in imageExtensions) name to file.uri else null
        }.sortedBy { it.first }

        val currentIndex = images.indexOfFirst { it.second == currentWallpaperUri }
        images.getOrNull(currentIndex + 1)?.second ?: images.firstOrNull()?.second
    }

    fun isColorDark(color: Color): Boolean {
        val darkness = 1 - (0.299 * color.red + 0.587 * color.green + 0.114 * color.blue)
        return darkness >= 0.5
    }
    fun getFontWeightFromString(string: String): FontWeight {
        when (string) {
            "Light" -> return FontWeight.Light
            "Normal" -> return FontWeight.Normal
            "Bold" -> return FontWeight.Bold
        }
        return FontWeight.Normal
    }
    fun randomCode(input: String, length: Int = 6): String {
        // Create SHA-256 hash
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(input.toByteArray())
        val hexString = hashBytes.joinToString("") { "%02x".format(it) }

        // Convert to alphanumeric and truncate
        return hexString
            .filter { it.isLetterOrDigit() }
            .take(length)
            .lowercase()
    }
    fun String.removeAccents(): String {
        val normalized = Normalizer.normalize(this, Normalizer.Form.NFD)
        return normalized.replace(Regex("\\p{Mn}+"), "") // Remove non-spacing marks
    }
    fun doesMatchSearch(query: String, text: String?): Boolean {
        if (query.isBlank()) return true
        if (text == null) return false
        val cleanQuery = query.removeAccents()
        val cleanText = text.removeAccents()
        return cleanText.contains(cleanQuery, ignoreCase = true)
    }
    fun isDefaultLauncher(context: Context): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_MAIN)
            intent.addCategory(Intent.CATEGORY_HOME)
            val resolveInfo = context.packageManager.resolveActivity(intent, 0)
            resolveInfo?.activityInfo?.packageName == context.packageName
        } catch (e: Exception) {
            Log.e("CommonUtil", "Error checking if default launcher", e)
            false // Default to false if we cannot determine status
        }
    }
    suspend fun setBackgroundImageFromImageUri(context:Context, wallpaperDirectory:Uri): Boolean {
        val currentWallpaperImageUri = PreferenceManager.getBackgroundImageUri(context)
        val nextLocalImageUri = getNextWallpaperImageUri(
            context,
            wallpaperDirectory,
            currentWallpaperImageUri)
        if(nextLocalImageUri != null && currentWallpaperImageUri != nextLocalImageUri){
            //copy file to app files
            val filename = getFileNameFromUri(context, nextLocalImageUri)
            if (filename != null) {
                // 2. Create a destination file in your app"s private storage
                val destinationFile = File.createTempFile("local-import-", ".image", context.filesDir)
                // 3. Copy the file
                val success = copyFileFromUri(context, nextLocalImageUri, destinationFile)
                if (success) {
                    PreferenceManager.setBackgroundImageUri(context, nextLocalImageUri)
                    val immutableFile = File(context.filesDir, "local-${com.jeerovan.comfer.spatial.sha256(destinationFile)}.image")
                    if (immutableFile.exists()) destinationFile.delete()
                    else check(destinationFile.renameTo(immutableFile))
                    val newFilePath = immutableFile.absolutePath
                    val oldFilePath:String? = PreferenceManager.getBackgroundImagePath(context)
                    PreferenceManager.setBackgroundImagePath(
                        context,
                        newFilePath
                    )
                    PreferenceManager.setWallpaperApplied(context,false)
                    if(oldFilePath != null && oldFilePath != newFilePath) {
                        val oldFile = File(oldFilePath)
                        oldFile.delete()
                    }
                    setWallpaperThemedColors(context, File(newFilePath))
                    return withContext(Dispatchers.IO) {
                        setWallpaper(context)
                    }
                }
            }
        }
        // A directory with a single, already selected image is a successful no-op.
        return nextLocalImageUri != null && currentWallpaperImageUri == nextLocalImageUri
    }
    @Volatile
    private var httpClientCache: HttpClient? = null

    /**
     * Returns a cached HttpClient configured with the custom SSL trust store.
     * HttpClient creation (connection pool, SSL context) is expensive, so we
     * reuse a single instance per process instead of rebuilding it on every
     * fetchImageData() call.
     */
    private fun getHttpClient(context: Context): HttpClient {
        httpClientCache?.let { return it }
        return synchronized(this) {
            httpClientCache?.let { return it }
            val (sslSocketFactory, trustManager) = SSLHelper.createSslSocketFactory(
                context.applicationContext,
                R.raw.cacert
            )
            val connectionSpecs = listOf(
                ConnectionSpec.MODERN_TLS,
                ConnectionSpec.COMPATIBLE_TLS
            )
            HttpClient(OkHttp) {
                engine {
                    config {
                        sslSocketFactory(sslSocketFactory, trustManager)
                        connectionSpecs(connectionSpecs)
                        proxySelector(SafeProxySelector(ProxySelector.getDefault()))
                    }
                }
                install(ContentNegotiation) {
                    json(Json {
                        ignoreUnknownKeys = true
                    })
                }
            }.also { httpClientCache = it }
        }
    }

    /**
     * Closes the cached HttpClient. Safe to call when the app is being
     * torn down (e.g. from Application.onTerminate or a lifecycle observer).
     */
    fun closeHttpClient() {
        synchronized(this) {
            httpClientCache?.close()
            httpClientCache = null
        }
    }

    // Call under WallpaperWorkCoordinator so foreground and background refreshes
    // share the same persisted schedule and cannot select two images concurrently.
    internal suspend fun refreshWallpaper(
        context: Context,
        manualChange: Boolean = false,
    ): ImageWorkOutcome {
        val enabled = PreferenceManager.getAutoWallpapers(context)
        val now = System.currentTimeMillis()
        val schedule = wallpaperSchedule(context, now)
        // Monochrome/battery-saver rendering is independent of photo rotation.
        if (PreferenceManager.getMonochrome(context) &&
            PreferenceManager.getAppliedWallpaperImage(context) !=
            PreferenceManager.getBackgroundImagePath(context)) {
            if (!setWallpaper(context)) return ImageWorkOutcome.RETRY
        }
        val preload = CloudWallpaperPreload(context)
        if (!enabled) {
            if (PreferenceManager.getBackgroundImagePath(context) != null ||
                PreferenceManager.getWallpaperDirectory(context) != null || PreferenceManager.isBatterySaver(context)) {
                return ImageWorkOutcome.SUCCESS
            }
            val prepared = try { preload.prepare(schedule) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                Log.w("WallpaperPreload", "First wallpaper preparation will retry", error)
                false
            }
            // Enabling while this worker is preparing must not lose the refresh
            // to WorkManager's KEEP policy for the already-running request.
            if (PreferenceManager.getAutoWallpapers(context)) return refreshWallpaper(context)
            return if (prepared) ImageWorkOutcome.SUCCESS else ImageWorkOutcome.RETRY
        }
        val directory = PreferenceManager.getWallpaperDirectory(context)
        if (!manualChange && directory == null && PreferenceManager.getBackgroundImagePath(context) == null) {
            preload.imageFor(schedule)?.let { image ->
                PreferenceManager.setTempImageData(context, Json.encodeToString(image))
                PreferenceManager.setString(context, PreferenceManager.WALLPAPER_PENDING_PERIOD, schedule.periodKey)
            }
        }
        val outcome = runScheduledImageWork(
            enabled = enabled,
            manualChange = manualChange,
            frequency = PreferenceManager.getWallpaperFrequency(context),
            lastSuccess = PreferenceManager.getLong(context, PreferenceManager.WALLPAPER_LAST_SUCCESS, 0L),
            now = now,
            hasPendingImage = PreferenceManager.newImageAvailable(context) ||
                (!PreferenceManager.getWallpaperApplied(context) && PreferenceManager.getBackgroundImagePath(context) != null),
            fetch = {
                fetchImageData(context, schedule.cloudRequestHour).also { fetched ->
                    if (fetched) PreferenceManager.setString(context, PreferenceManager.WALLPAPER_PENDING_PERIOD, schedule.periodKey)
                }
            },
            download = { downloadImage(context) {
                PreferenceManager.getAutoWallpapers(context) &&
                    PreferenceManager.getWallpaperDirectory(context) == directory &&
                    wallpaperSchedule(context, System.currentTimeMillis()).periodKey == schedule.periodKey
            } },
            recordSuccess = {
                PreferenceManager.setLong(
                    context, PreferenceManager.WALLPAPER_LAST_SUCCESS, now,
                )
                PreferenceManager.setString(context, PreferenceManager.WALLPAPER_LAST_PERIOD, schedule.periodKey)
            },
            schedule = schedule,
            lastPeriod = PreferenceManager.getString(context, PreferenceManager.WALLPAPER_LAST_PERIOD, null),
            pendingPeriod = PreferenceManager.getString(context, PreferenceManager.WALLPAPER_PENDING_PERIOD, null),
        )
        if (outcome != ImageWorkOutcome.SUCCESS) return outcome
        return if (prefetchCloudSpatial(context)) ImageWorkOutcome.SUCCESS else ImageWorkOutcome.RETRY
    }

    private suspend fun prefetchCloudSpatial(context: Context): Boolean {
        if (!PreferenceManager.getAutoWallpapers(context) || PreferenceManager.getWallpaperDirectory(context) != null) return true
        val path = PreferenceManager.getBackgroundImagePath(context) ?: return true
        val image = cloudWallpaperForPath(path, PreferenceManager.getImageDataString(context, null)) ?: return true
        return try {
            val resolved = resolveCloudSpatialMetadata(image) { fetchWallpaperDetails(context, it) }
            if (PreferenceManager.getBackgroundImagePath(context) != path ||
                PreferenceManager.getImageData(context) != image) return true
            if (resolved != image) PreferenceManager.setImageDataString(context, Json.encodeToString(resolved))
            if (!resolved.spatialSceneUrl.isNullOrBlank() || !resolved.depthUrl.isNullOrBlank()) {
                LocalSpatialRepository.cacheCloudScene(context, File(path), resolved)
            }
            true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            Log.w("WallpaperPreload", "Cloud spatial preparation will retry", error)
            false
        }
    }

    internal suspend fun fetchCloudWallpaper(context: Context, hour: Int): ImageData =
        getHttpClient(context).get("https://comfer.jeerovan.com/api") {
            parameter("name", PreferenceManager.getUsername(context))
            parameter("hour", hour)
        }.body()

    internal suspend fun fetchWallpaperDetails(context: Context, id: Int): ImageData =
        getHttpClient(context).get("https://comfer.jeerovan.com/api/wallpapers/$id").body()

    private suspend fun fetchImageData(applicationContext: Context, cloudHour: Int): Boolean {
        val wallpaperDirectory = PreferenceManager.getWallpaperDirectory(applicationContext)
        if (wallpaperDirectory != null) {
            PreferenceManager.setBoolean(applicationContext, PreferenceManager.IMAGE_AVAILABLE, false)
            PreferenceManager.clear(applicationContext, PreferenceManager.KEY_TEMP_IMAGE_DATA)
            return setBackgroundImageFromImageUri(applicationContext, wallpaperDirectory.toUri())
        }
        return try {
            val response = fetchCloudWallpaper(applicationContext, cloudHour)
            // A previous day's failed download must not replace this phase's
            // image, including when the server returns the already-current ID.
            PreferenceManager.setBoolean(applicationContext, PreferenceManager.IMAGE_AVAILABLE, false)
            PreferenceManager.clear(applicationContext, PreferenceManager.KEY_TEMP_IMAGE_DATA)
            PreferenceManager.saveImageData(applicationContext, response)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("FetchImageData", e.toString())
            false
        }
    }
    fun getLaunchIntentSafe(context: Context, packageName: String): Intent? {
        return try {
            context.packageManager.getLaunchIntentForPackage(packageName)
        } catch (e: Exception) {
            Log.e("CommonUtil", "Error getting launch intent for $packageName", e)
            null
        }
    }
    suspend fun setWallpaperThemedColors(context: Context, file: File){
        withContext(Dispatchers.IO) {
            if (!file.exists()) return@withContext null

            val bitmap = decodeWallpaperBitmap(file, 512, 512) ?: return@withContext null
            try {
                setWallpaperThemedColors(context, bitmap, file)
            } finally {
                // 5. Important: Recycle the bitmap immediately as we only needed it for colors
                bitmap.recycle()
            }
        }
    }
    suspend fun downloadImage(applicationContext: Context, stillCurrent: () -> Boolean = { true }): Boolean {
        if (!stillCurrent()) return false
        if (PreferenceManager.newImageAvailable(applicationContext)) {
            Log.i("DownloadImage", "Downloading New Image")
            val tempImageData: ImageData? =
                PreferenceManager.getTempImageData(applicationContext)
            if (tempImageData != null) {
                val imageUrl = tempImageData.imageUrl
                val (targetWidth, targetHeight) = getWallpaperTargetSize(applicationContext)
                val sourceFile = File.createTempFile(
                    "comfer_wallpaper_source_",
                    ".tmp",
                    applicationContext.cacheDir,
                )
                try {
                    val preload = CloudWallpaperPreload(applicationContext)
                    val preparedSource = preload.sourceFor(tempImageData)
                    if (preparedSource != null) preparedSource.copyTo(sourceFile, overwrite = true)
                    else if (!downloadFileWithinLimit(applicationContext, imageUrl, sourceFile)) {
                        return false
                    }
                    val bitmap = decodeWallpaperBitmap(sourceFile, targetWidth, targetHeight)
                        ?: run { if (preparedSource != null) preload.clear(); return false }
                    try {
                        if (!stillCurrent()) return false
                        val filename = "comfer_${tempImageData.id}.jpg"
                        val file = File(applicationContext.filesDir, filename)
                        FileOutputStream(file).use { stream ->
                            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, stream)) {
                                file.delete()
                                return false
                            }
                        }
                        Log.i("DownloadImage","Downloaded: $filename")
                        if (!stillCurrent()) return false
                        try { preload.adoptScene(tempImageData, file) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) { Log.w("WallpaperPreload", "Prepared scene import deferred", error) }
                        if (!stillCurrent()) return false
                        val oldFilePath:String? = PreferenceManager.getBackgroundImagePath(applicationContext)
                        PreferenceManager.setBackgroundImagePath(
                            applicationContext,
                            file.absolutePath
                        )
                        PreferenceManager.setImageDownloaded(applicationContext)
                        PreferenceManager.setWallpaperApplied(applicationContext,false)
                        // delete old file
                        if(oldFilePath != null && oldFilePath != file.absolutePath) {
                            val oldFile = File(oldFilePath)
                            oldFile.delete()
                            Log.i("DownloadImage","Deleted: $oldFilePath")
                        }
                        setWallpaperThemedColors(applicationContext, bitmap)
                        if (!applyWallpaperBitmap(applicationContext, bitmap, file.absolutePath)) {
                            return false
                        }
                        preload.clear()
                    } finally {
                        bitmap.recycle()
                    }
                } finally {
                    sourceFile.delete()
                }
            } else {
                return false
            }
        } else if (!PreferenceManager.getWallpaperApplied(applicationContext) ||
            PreferenceManager.getMonochrome(applicationContext)) {
            val currentWallpaperFilePath = PreferenceManager.getBackgroundImagePath(applicationContext)
            if (!PreferenceManager.getWallpaperApplied(applicationContext) ||
                PreferenceManager.getAppliedWallpaperImage(applicationContext) != currentWallpaperFilePath) {
                if (!setWallpaper(applicationContext)) return false
            }
        }
        return true
    }
    suspend fun setWallpaper(context: Context): Boolean = withContext(Dispatchers.IO) {
        val filePath = PreferenceManager.getBackgroundImagePath(context)
            ?: return@withContext false
        val (targetWidth, targetHeight) = getWallpaperTargetSize(context)
        val bitmap = decodeWallpaperBitmap(File(filePath), targetWidth, targetHeight)
            ?: return@withContext false
        try {
            applyWallpaperBitmap(context, bitmap, filePath)
        } finally {
            bitmap.recycle()
        }
    }

    // Call under WallpaperWorkCoordinator to keep the current source alive while
    // decoding. Opting in must also work when Home already has this image.
    internal suspend fun setLockScreenWallpaper(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (!PreferenceManager.getWallpaperOnLockScreen(context)) return@withContext false
        val filePath = PreferenceManager.getBackgroundImagePath(context) ?: return@withContext false
        val (targetWidth, targetHeight) = getWallpaperTargetSize(context)
        val bitmap = decodeWallpaperBitmap(File(filePath), targetWidth, targetHeight)
            ?: return@withContext false
        try {
            // The setting may have been turned off while waiting or decoding.
            if (!PreferenceManager.getWallpaperOnLockScreen(context)) return@withContext false
            InstallationWallpaper.apply(context, bitmap, WallpaperManager.FLAG_LOCK)
        } catch (error: IOException) {
            Log.e("CommonUtil", "Could not apply lock wallpaper", error)
            false
        } catch (error: RuntimeException) {
            Log.e("CommonUtil", "Wallpaper service rejected lock bitmap", error)
            false
        } finally {
            bitmap.recycle()
        }
    }

    internal suspend fun downloadFileWithinLimit(
        context: Context,
        imageUrl: String,
        destination: File,
    ): Boolean {
        return try {
            downloadWithinLimit(
                getHttpClient(context), imageUrl, destination, MAX_WALLPAPER_SOURCE_BYTES,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("DownloadImage", "Wallpaper download failed", e)
            false
        }
    }

    private fun decodeWallpaperBitmap(
        file: File,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap? {
        return decodeBoundedWallpaper(file, targetWidth, targetHeight)
    }

    private suspend fun applyWallpaperBitmap(
        context: Context,
        bitmap: Bitmap,
        filePath: String,
    ): Boolean {
        if (isDefaultLauncher(context)) {
            val setWallpaperOnLockScreen = PreferenceManager.getWallpaperOnLockScreen(context)
            val flag = if (setWallpaperOnLockScreen) {
                WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
            } else {
                WallpaperManager.FLAG_SYSTEM
            }
            try {
                if (!InstallationWallpaper.apply(context, bitmap, flag)) return false
            } catch (e: IOException) {
                Log.e("CommonUtil", "Could not apply wallpaper", e)
                return false
            } catch (e: RuntimeException) {
                // Android 16 OEM builds have thrown IllegalArgumentException from
                // setBitmapWithCrops when their WallpaperDescription is invalid.
                Log.e("CommonUtil", "Wallpaper service rejected bitmap", e)
                return false
            }
            PreferenceManager.setAppliedWallpaperImage(context, filePath)
        } else {
            PreferenceManager.setAppliedWallpaperImage(context, null)
        }
        // Completion belongs to the pipeline, not to a later Activity callback.
        PreferenceManager.setWallpaperApplied(context, true)
        return true
    }

    private suspend fun setWallpaperThemedColors(context: Context, bitmap: Bitmap, source: File? = null) {
        val colors = withContext(wallpaperProcessingDispatcher) {
            val palette = Palette.from(bitmap).generate()
            val (textColors, backdrop) = widgetPalette(bitmap)
            intArrayOf(
                palette.lightMutedSwatch?.rgb
                    ?: Color.White.copy(alpha = 0.7f).toArgb(),
                palette.lightMutedSwatch?.bodyTextColor
                    ?: palette.darkVibrantSwatch?.rgb
                    ?: Color.Black.toArgb(),
                palette.darkMutedSwatch?.rgb
                    ?: Color.Black.copy(alpha = 0.7f).toArgb(),
                palette.darkMutedSwatch?.titleTextColor
                    ?: palette.lightVibrantSwatch?.rgb
                    ?: Color.White.toArgb(),
                textColors.textColor.toArgb(),
                textColors.shadowColor.toArgb(),
                // Icons and Glass without Wallpaper colors still use the entire photo.
                palette.dominantSwatch?.rgb ?: bitmap.getPixel(bitmap.width / 2, bitmap.height / 2),
                backdrop,
            )
        }
        PreferenceManager.setThemedColors(
            context,
            colors[0],
            colors[1],
            colors[2],
            colors[3],
            colors[4],
            colors[5],
            colors[6],
            colors[7],
            source,
        )
        context.dataStore.edit { preferences ->
            preferences[PreferenceKeys.WALLPAPER_UPDATE] = System.currentTimeMillis()
        }
    }

    private fun getWallpaperTargetSize(context: Context): Pair<Int, Int> {
        val wallpaperManager = WallpaperManager.getInstance(context)
        val metrics = context.resources.displayMetrics
        val desiredWidth = wallpaperManager.desiredMinimumWidth
            .takeIf { it > 0 } ?: (metrics.widthPixels * 2)
        val desiredHeight = wallpaperManager.desiredMinimumHeight
            .takeIf { it > 0 } ?: metrics.heightPixels
        return desiredWidth.coerceIn(1, MAX_WALLPAPER_DIMENSION) to
            desiredHeight.coerceIn(1, MAX_WALLPAPER_DIMENSION)
    }

    fun getShapeFromString(iconShape:String?="circle"): Shape{
        return when (iconShape) {
            "pebble" -> {
                PebbleShape()
            }
            "cloud" -> {
                FlowerShape(angle = 45.0f)
            }
            "squircle" -> {
                RoundedCornerShape(0.0f)
            }
            "cutcorner" -> {
                CutCornerShape(0.dp)
            }
            "flower" -> {
                FlowerShape(petalCount = 7)
            }
            "circle" -> {
                CircleShape
            }
            else -> {
                CircleShape
            }
        }
    }
    fun getShapeFromShape(shape:Shape, size: Dp):Shape{
        var iconShape = shape
        when (shape) {
            CircleShape -> {
                iconShape  = shape
            }
            is RoundedCornerShape -> {
                val cornerRadius = size * 0.425f
                iconShape = RoundedCornerShape(cornerRadius)
            }
            is CutCornerShape -> {
                val cornerCut = size * 0.225f
                iconShape = CutCornerShape(cornerCut)
            }
        }
        return iconShape
    }
    fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val (height: Int, width: Int) = options.run { outHeight to outWidth }
        var inSampleSize = 1

        if (height > reqHeight || width > reqWidth) {
            val halfHeight: Int = height / 2
            val halfWidth: Int = width / 2

            // Calculate the largest inSampleSize value that is a power of 2 and keeps both
            // height and width larger than the requested height and width.
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }
    fun getKeyTextObject(option: String,context: Context) : KeyTextObject {
        return when(option) {
            "H12" -> KeyTextObject(option,option)
            "H24" -> KeyTextObject(option,option)
            "Hourly" -> KeyTextObject(context.getString(R.string.update_frequency_hour),option)
            "Daily" -> KeyTextObject(context.getString(R.string.update_frequency_day),option)
            "Light" -> KeyTextObject(context.getString(R.string.font_weight_light),option)
            "Normal" -> KeyTextObject(context.getString(R.string.font_weight_normal),option)
            "Bold" -> KeyTextObject(context.getString(R.string.font_weight_bold),option)
            else -> KeyTextObject(option,option)
        }
    }

    private fun widgetPalette(bitmap: Bitmap): Pair<VibrantTextColorStyle, Int> {
        // One small, even-height sample on the wallpaper dispatcher. Nearest-neighbor
        // sampling keeps the sky out of the lower half, even for a one-row source.
        val sample = Bitmap.createScaledBitmap(bitmap, 64, 128, false)
        try {
            val lower = Palette.from(sample).setRegion(0, 64, 64, 128).generate()
            val swatch = lower.vibrantSwatch ?: lower.lightVibrantSwatch
            val text = swatch?.rgb?.let { Color(it) } ?: Color.White
            val shadow = if (isColorDark(text)) Color.White else Color.Black
            // Include black and white when estimating the background behind the widgets.
            val upper = Palette.from(sample).setRegion(0, 0, 64, 64)
                .clearFilters().maximumColorCount(8).generate()
            val backdrop = upper.dominantSwatch?.rgb ?: sample.getPixel(32, 32)
            return VibrantTextColorStyle(text, shadow) to backdrop
        } finally {
            if (sample !== bitmap) sample.recycle()
        }
    }
}
