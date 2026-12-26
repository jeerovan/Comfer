package com.jeerovan.comfer.spatial

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import coil.size.Precision
import com.jeerovan.comfer.R
import com.jeerovan.comfer.utils.SSLHelper
import com.jeerovan.comfer.utils.copyStreamWithLimit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal const val LOCAL_SPATIAL = "local_spatial"
internal const val PIPELINE_VERSION = "depth-v1-layers-v4"

internal fun spatialPreferences(context: Context) = context.getSharedPreferences("spatial_wallpapers", Context.MODE_PRIVATE)

internal enum class PreparationStage { MODEL, DEPTH, SUBJECT, SAVING }
internal sealed interface LocalSpatialStatus {
    data object Idle : LocalSpatialStatus
    data class Preparing(val source: String, val stage: PreparationStage, val progress: Float? = null) : LocalSpatialStatus
    data class Ready(val source: String, val directory: File) : LocalSpatialStatus
    data class Failed(val source: String) : LocalSpatialStatus
}

internal data class LocalLayer(val bitmap: Bitmap, val mesh: DepthMesh)
internal data class LocalScene(val layers: List<LocalLayer>)

/** App-owned work survives Activity recreation. A single mutex bounds native ML memory. */
internal object LocalSpatialRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var job: Job? = null
    private var request: String? = null
    private var selectedPath: String? = null
    private var requestedDepth: Pair<String?, String?>? = null
    private var generation = 0L
    private val mutableStatus = MutableStateFlow<LocalSpatialStatus>(LocalSpatialStatus.Idle)
    val status = mutableStatus.asStateFlow()

    @Synchronized
    fun prepare(context: Context, path: String?, enabled: Boolean, retry: Boolean = false, invalidateCache: Boolean = false, cloudDepthUrl: String? = null, cloudSceneUrl: String? = null) {
        val next = path?.takeIf { enabled }
        val cloudRequest = cloudDepthUrl to cloudSceneUrl
        if (request == next && selectedPath == path && requestedDepth == cloudRequest && !retry) return
        selectedPath = path
        requestedDepth = cloudRequest
        request = next
        val ticket = ++generation
        job?.cancel()
        mutableStatus.value = if (next == null) LocalSpatialStatus.Idle else
            LocalSpatialStatus.Preparing(next, PreparationStage.MODEL)
        val app = context.applicationContext
        job = scope.launch {
            try {
                mutex.withLock {
                    ensureActive()
                    val cache = sceneCache(app)
                    // A transient null while Home starts/stops is not a wallpaper change.
                    if (path != null) cache.select(path)
                    cache.pruneExpired()
                    if (next == null) {
                        cache.maintain()
                        return@withLock
                    }
                    val source = File.createTempFile("spatial-source-", ".image", app.cacheDir)
                    try {
                        File(next).inputStream().use { input -> source.outputStream().use { output ->
                            check(copyStreamWithLimit(input, output, 50L * 1024 * 1024))
                        } }
                        val key = sceneKey(source, cloudDepthUrl, cloudSceneUrl)
                        val cloud = cloudSceneUrl != null || cloudDepthUrl != null
                        val destination = cache.directory(key, cloud)
                        if (invalidateCache) cache.invalidate(key, cloud)
                        if (cache.find(key, cloud) == null) {
                            destination.deleteRecursively()
                            check(destination.parentFile!!.isDirectory || destination.parentFile!!.mkdirs())
                            val staging = File(destination.parentFile, "$key.partial")
                            staging.deleteRecursively()
                            check(staging.mkdirs())
                            try {
                                if (cloudSceneUrl != null) generateCloudScene(app, cloudSceneUrl, staging)
                                else if (cloudDepthUrl != null) generateCloud(app, source, cloudDepthUrl, staging)
                                else generate(app, source.path, staging, ticket, next)
                                ensureActive()
                                check(staging.renameTo(destination))
                            } finally { staging.deleteRecursively() }
                        }
                        ensureActive()
                        cache.activate(key, cloud, next)
                        publish(ticket, LocalSpatialStatus.Ready(next, destination))
                        // Cache housekeeping must never turn a successfully prepared scene into an error.
                        try { cache.maintain() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) { android.util.Log.w("LocalSpatial", "Cache maintenance deferred", error) }
                    } finally { source.delete() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("LocalSpatial", "Wallpaper preparation failed", error)
                if (next != null) publish(ticket, LocalSpatialStatus.Failed(next))
            } catch (_: OutOfMemoryError) {
                if (next != null) publish(ticket, LocalSpatialStatus.Failed(next))
            } catch (_: LinkageError) {
                if (next != null) publish(ticket, LocalSpatialStatus.Failed(next))
            }
        }
    }

    private fun sceneKey(source: File, depthUrl: String?, sceneUrl: String?): String {
        val asset = sceneUrl ?: depthUrl
        val suffix = if (asset == null) PIPELINE_VERSION else "cloud-v2-" +
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(((if (sceneUrl != null) "scene:" else "depth:") + asset).toByteArray())
                .joinToString("") { "%02x".format(it) }
        return sha256(source) + "-" + suffix
    }

    internal suspend fun generateCloudAssets(context: Context, source: File,
        image: com.jeerovan.comfer.ImageData, output: File) {
        when {
            !image.spatialSceneUrl.isNullOrBlank() -> generateCloudScene(context, image.spatialSceneUrl, output)
            !image.depthUrl.isNullOrBlank() -> generateCloud(context, source, image.depthUrl, output)
            else -> error("Cloud wallpaper has no spatial assets")
        }
    }

    /** Prepares the current cloud scene without enabling 3D or publishing renderer state. */
    internal suspend fun cacheCloudScene(context: Context, source: File,
        image: com.jeerovan.comfer.ImageData, prepared: File? = null) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cache = sceneCache(context)
            cache.select(source.path)
            val key = sceneKey(source, image.depthUrl, image.spatialSceneUrl)
            val destination = cache.directory(key, true)
            if (cache.find(key, true) == null) {
                val staging = File(destination.parentFile, "$key.partial")
                staging.deleteRecursively()
                check(staging.mkdirs())
                try {
                    if (prepared != null && validScene(prepared)) prepared.copyRecursively(staging, overwrite = true)
                    else generateCloudAssets(context, source, image, staging)
                    currentCoroutineContext().ensureActive()
                    check(validScene(staging))
                    destination.deleteRecursively()
                    check(staging.renameTo(destination))
                } finally { staging.deleteRecursively() }
            }
            cache.activate(key, true, source.path)
            cache.maintain()
        }
    }

    private suspend fun sceneCache(context: Context): SpatialSceneCache {
        val coroutine = currentCoroutineContext()
        return SpatialSceneCache(File(context.noBackupFilesDir, "local-spatial"),
            File(context.noBackupFilesDir, "cloud-spatial"), ::validScene,
            checkpoint = { coroutine.ensureActive() })
    }

    /** Reuses existing startup/background work; never performs model inference or downloads. */
    internal suspend fun maintainCache(context: Context) = withContext(Dispatchers.IO) {
        try {
            // Housekeeping must not delay startup or wallpaper rotation behind native inference.
            if (!mutex.tryLock()) return@withContext
            try {
                val cache = sceneCache(context)
                cache.select(com.jeerovan.comfer.PreferenceManager.getBackgroundImagePath(context))
                cache.maintain()
            } finally { mutex.unlock() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { android.util.Log.w("LocalSpatial", "Cache maintenance deferred", error) }
    }

    @Synchronized
    private fun publish(ticket: Long, value: LocalSpatialStatus) {
        if (generation == ticket) mutableStatus.value = value
    }

    private suspend fun generate(context: Context, sourceFile: String, output: File, ticket: Long, source: String = sourceFile) {
        val model = ensureDepthModel(context) {
            publish(ticket, LocalSpatialStatus.Preparing(source, PreparationStage.MODEL, it))
        }
        currentCoroutineContext().ensureActive()
        val bitmap = decodeLocalWallpaper(context, File(sourceFile))
        try {
            publish(ticket, LocalSpatialStatus.Preparing(source, PreparationStage.DEPTH))
            val depth = estimateDepth(model, bitmap)
            currentCoroutineContext().ensureActive()
            publish(ticket, LocalSpatialStatus.Preparing(source, PreparationStage.SUBJECT))
            var mask = try { segmentSubject(context, bitmap) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                android.util.Log.i("LocalSpatial", "Subject segmentation unavailable; using continuous depth", error)
                null
            }
            currentCoroutineContext().ensureActive()
            publish(ticket, LocalSpatialStatus.Preparing(source, PreparationStage.SAVING))
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            if (mask != null && !hasReliableSubjectBoundary(pixels, mask, bitmap.width, bitmap.height)) {
                android.util.Log.i("LocalSpatial", "Incomplete or low-contrast cutout; using continuous depth")
                mask = null
            }
            writeLocalLayers(bitmap, depth, mask, pixels, output)
        } finally { bitmap.recycle() }
    }

    /** Shared generated/cache format: opaque reconstructed background, then far-to-near cutouts. */
    internal suspend fun writeLocalLayers(bitmap: Bitmap, depth: SpatialDepth, mask: FloatArray?,
                                         pixels: IntArray, output: File) {
        val plan = mask?.let { planSubjectLayers(it, bitmap.width, bitmap.height, depth) }
        if (plan == null || plan.depths.isEmpty()) {
            writeBitmap(bitmap, File(output, "background.png"))
            writeMesh(depth.mesh(), File(output, "background.depth"))
            File(output, "ready").writeText("1")
            return
        }
        val filled = fillSubjectBackground(pixels, mask!!, bitmap.width, bitmap.height)
        val background = Bitmap.createBitmap(filled, bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        try { writeBitmap(background, File(output, "background.png")) }
        finally { background.recycle() }
        writeMesh(depth.mesh(false), File(output, "background.depth"))
        val names = spatialLayerNames(plan.depths.size + 1)
        // Build/write one cutout at a time; do not retain four working bitmaps during ML preparation.
        for (index in plan.depths.indices) {
            currentCoroutineContext().ensureActive()
            for (i in pixels.indices) filled[i] = if (plan.labels[i] == index + 1)
                (pixels[i] and 0x00ffffff) or ((mask[i] * 255).toInt().coerceIn(0, 255) shl 24) else 0
            val layer = Bitmap.createBitmap(filled, bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            try { writeBitmap(layer, File(output, "${names[index + 1]}.png")) }
            finally { layer.recycle() }
            val mesh = depth.mesh(true)
            if (plan.depths.size > 1) {
                val mean = plan.depths[index]
                for (i in mesh.depths.indices) {
                    val original = (mesh.depths[i] - 0.65f) / 0.35f
                    mesh.depths[i] = (0.35f + mean * 0.65f + (original - mean) * 0.08f).coerceIn(0.35f, 1f)
                }
            }
            writeMesh(mesh, File(output, "${names[index + 1]}.depth"))
        }
        currentCoroutineContext().ensureActive()
        File(output, "ready").writeText(names.size.toString())
    }

    /** Static assets only: neither cloud path downloads or invokes an ML model. */
    private suspend fun generateCloud(context: Context, source: File, url: String, output: File) {
        val depth = AssetDownloader(context).downloadAsset(url, 1024L * 1024)
        val mesh = DepthMesh.parse(depth.toString(Charsets.UTF_8))
        val bitmap = decodeLocalWallpaper(context, source)
        try { writeBitmap(bitmap, File(output, "background.png")) }
        finally { bitmap.recycle() }
        writeMesh(mesh, File(output, "background.depth"))
        File(output, "ready").writeText("1")
    }

    internal suspend fun generateCloudScene(context: Context, url: String, output: File,
        fetch: suspend (String, Long) -> ByteArray = AssetDownloader(context)::downloadAsset) {
        requireHttpsAsset(url)
        // A socket read can return normally after the scene was superseded.
        // Do not start another download or decode while holding the scene lock.
        suspend fun loadAsset(asset: String, limit: Long): ByteArray {
            currentCoroutineContext().ensureActive()
            val bytes = fetch(asset, limit)
            currentCoroutineContext().ensureActive()
            return bytes
        }
        val manifest = SpatialSceneManifest.parse(loadAsset(url, 64L * 1024).toString(Charsets.UTF_8))
        val names = spatialLayerNames(manifest.layers.size)
        var width = 0; var height = 0
        for ((index, asset) in manifest.layers.withIndex()) {
            val mesh = DepthMesh.parse(loadAsset(asset.depthUrl, 1024L * 1024).toString(Charsets.UTF_8))
            val temporary = File.createTempFile("cloud-layer-", ".image", context.cacheDir)
            try {
                temporary.writeBytes(loadAsset(asset.imageUrl, 25L * 1024 * 1024))
                currentCoroutineContext().ensureActive()
                val decoded = decodeWallpaperDrawable(context, temporary)
                val bitmap = if (decoded.config == Bitmap.Config.ARGB_8888) decoded else copyArgb(decoded)
                try {
                    if (index == 0) { width = bitmap.width; height = bitmap.height }
                    require(bitmap.width == width && bitmap.height == height) { "Layer canvases must match" }
                    if (index == 0) {
                        val row = IntArray(width)
                        for (y in 0 until height) {
                            bitmap.getPixels(row, 0, width, 0, y, width, 1)
                            require(row.all { it ushr 24 == 255 }) { "Background must be opaque" }
                        }
                    }
                    val target = File(output, "${names[index]}.png")
                    if (bitmap !== decoded || !canReuseCloudPng(temporary, bitmap) || !temporary.renameTo(target)) {
                        writeBitmap(bitmap, target)
                    }
                } finally { if (bitmap !== decoded) bitmap.recycle() }
                writeMesh(mesh, File(output, "${names[index]}.depth"))
            } finally { temporary.delete() }
        }
        currentCoroutineContext().ensureActive()
        File(output, "ready").writeText(names.size.toString())
    }

    // One downloader per scene. Parse the bundled CAs only after validating the first URL.
    private class AssetDownloader(context: Context) {
        private val sceneSocketFactory by lazy {
            SSLHelper.createSslSocketFactory(context, R.raw.cacert).first
        }

        suspend fun downloadAsset(url: String, limit: Long): ByteArray {
            currentCoroutineContext().ensureActive()
            requireHttpsAsset(url)
            val connection = (java.net.URL(url).openConnection() as javax.net.ssl.HttpsURLConnection).apply {
                // Match photo downloads: older Android trust stores lack current CAs.
                // Keep the platform's hostname verification and certificate validation.
                sslSocketFactory = sceneSocketFactory
                connectTimeout = 15_000
                readTimeout = 20_000
            }
            return try {
                currentCoroutineContext().ensureActive()
                val bytes = java.io.ByteArrayOutputStream()
                connection.getInputStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    val started = android.os.SystemClock.elapsedRealtime()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        check(android.os.SystemClock.elapsedRealtime() - started < 120_000) { "Asset download timed out" }
                        val read = input.read(buffer)
                        if (read < 0) break
                        check(bytes.size().toLong() + read <= limit) { "Spatial asset exceeds size limit" }
                        bytes.write(buffer, 0, read)
                    }
                }
                currentCoroutineContext().ensureActive()
                bytes.toByteArray()
            } finally { (connection as? java.net.HttpURLConnection)?.disconnect() }
        }
    }

    private fun writeBitmap(bitmap: Bitmap, file: File) {
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    /** The cache renderer uses BitmapFactory, while Coil can resize, orient or convert a download. */
    private fun canReuseCloudPng(source: File, prepared: Bitmap): Boolean {
        if (source.length() > prepared.byteCount) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, bounds)
        if (bounds.outMimeType != "image/png" || bounds.outWidth != prepared.width ||
            bounds.outHeight != prepared.height || bounds.outWidth !in 1..2048 || bounds.outHeight !in 1..2048) return false
        // BitmapFactory can return pixels for a truncated stream. Keep normalizing such downloads.
        if (source.length() < 12 || !RandomAccessFile(source, "r").use {
            it.seek(it.length() - 12)
            it.readInt() == 0 && it.readInt() == 0x49454e44 && it.readInt() == 0xae426082.toInt() // IEND + CRC
        }) return false
        val cached = BitmapFactory.decodeFile(source.path) ?: return false
        return try {
            (android.os.Build.VERSION.SDK_INT < 26 || cached.colorSpace == prepared.colorSpace) && cached.sameAs(prepared)
        } finally { cached.recycle() }
    }

    private fun writeMesh(mesh: DepthMesh, file: File) {
        file.bufferedWriter().use { writer ->
            writer.append("${mesh.columns} ${mesh.rows}\n")
            for (value in mesh.depths) writer.append(value.toString()).append(' ')
        }
    }

    internal fun validScene(directory: File): Boolean = try {
        val count = File(directory, "ready").readText().toInt()
        var width = 0; var height = 0
        spatialLayerNames(count).all {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(File(directory, "$it.png").path, bounds)
            DepthMesh.parse(File(directory, "$it.depth").readText())
            if (width == 0) { width = bounds.outWidth; height = bounds.outHeight }
            bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048 && bounds.outWidth == width && bounds.outHeight == height
        }
    } catch (_: Exception) { false }

    suspend fun loadScene(directory: File): LocalScene = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(validScene(directory))
            val names = spatialLayerNames(File(directory, "ready").readText().toInt())
            val layers = mutableListOf<LocalLayer>()
            try {
                for (name in names) {
                    val mesh = DepthMesh.parse(File(directory, "$name.depth").readText())
                    val bitmap = BitmapFactory.decodeFile(File(directory, "$name.png").path)
                        ?: throw IOException("Prepared wallpaper is unreadable")
                    layers.add(LocalLayer(bitmap, mesh))
                }
                LocalScene(layers)
            } catch (error: Throwable) {
                layers.forEach { it.bitmap.recycle() }
                throw error
            }
        }
    }
}

/** Coil applies EXIF orientation; bound decoding without upscaling already-small layer assets. */
internal suspend fun decodeLocalWallpaper(context: Context, file: File): Bitmap =
    copyArgb(decodeWallpaperDrawable(context, file))

private fun copyArgb(bitmap: Bitmap): Bitmap =
    bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: throw IOException("Cannot copy wallpaper")

/** The drawable belongs to Coil. Callers may read its bitmap but must not recycle it. */
private suspend fun decodeWallpaperDrawable(context: Context, file: File): Bitmap {
    val result = context.imageLoader.execute(ImageRequest.Builder(context).data(file)
        .size(2048, 2048).scale(Scale.FIT).precision(Precision.INEXACT).allowHardware(false)
        .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()) as? SuccessResult
        ?: throw IOException("Cannot decode wallpaper")
    return (result.drawable as? BitmapDrawable)?.bitmap ?: throw IOException("Unsupported image")
}
