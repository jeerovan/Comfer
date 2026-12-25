package com.jeerovan.comfer

import com.google.crypto.tink.subtle.XChaCha20Poly1305
import com.jeerovan.comfer.notes.canonicalNoteId
import kotlinx.serialization.Serializable
import org.json.JSONObject
import java.util.UUID

/** Only the opaque ID leaves the encrypted Home manifest. Each replacement
 * uses a fresh object key, independent of the phone's folder and URI. */
@Serializable
internal data class LauncherWallpaper(
    val id: String, val key: String, val size: Int, val digest: String,
) {
    init {
        require(canonicalNoteId(id) && size in 41..MAX_CIPHER && digest.matches(Regex("[a-f0-9]{64}")))
        EnrollmentCrypto.decode(key, 32).fill(0)
    }

    override fun toString() = "LauncherWallpaper(encrypted)"

    fun descriptor() = JSONObject().put("payloadObject", id).put("ciphertextSize", size.toString())
        .put("ciphertextSha256", digest)

    fun open(scope: EnrollmentScope, encrypted: ByteArray): ByteArray {
        require(encrypted.size == size && EnrollmentCrypto.hex(encrypted) == digest)
        val secret = EnrollmentCrypto.decode(key, 32)
        try {
            return XChaCha20Poly1305(secret).decrypt(encrypted, context(scope, id))
        } finally { secret.fill(0) }
    }

    fun readVerified(scope: EnrollmentScope, transfers: LauncherNotePayloads): ByteArray {
        val bytes = open(scope, transfers.read(descriptor()))
        try {
            checkImage(bytes)
            return bytes
        } catch (error: Exception) {
            bytes.fill(0)
            throw error
        }
    }

    companion object {
        private fun checkImage(bytes: ByteArray) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0)
        }

        /** Read only Comfer's private copy. A stale URI, missing file or
         * concurrent rotation is a retry condition, never an implicit clear. */
        fun capture(context: android.content.Context, scope: EnrollmentScope, prefs: Map<String, String>,
                    transfers: LauncherNotePayloads): LauncherWallpaper? {
            val path = prefs[PreferenceManager.PREF_BACKGROUND_IMAGE]
            if (path.isNullOrBlank()) {
                check(prefs[PreferenceManager.WALLPAPER_URI].isNullOrBlank() &&
                    prefs[PreferenceManager.APPLIED_WALLPAPER_IMAGE].isNullOrBlank())
                return null
            }
            val source = java.io.File(path).canonicalFile
            require(source.parentFile == context.filesDir.canonicalFile)
            val name = source.name
            require((name.startsWith("local-") && name.endsWith(".image")) ||
                (name.startsWith("comfer_") && name.endsWith(".jpg")) ||
                name.startsWith("comfer_restored_wallpaper_"))
            val image = source.inputStream().use { input ->
                val size = input.channel.size()
                require(size in 1..MAX_BYTES.toLong())
                ByteArray(size.toInt()).also {
                    java.io.DataInputStream(input).readFully(it)
                    require(input.read() == -1)
                }
            }
            try {
                checkImage(image)
                return seal(scope, image) { id, data -> transfers.stageObject(data, id) }
            } finally { image.fill(0) }
        }

        // One owner-local immutable copy survives automatic rotation and
        // process death. LauncherHomes already moves local-*.image with the owner.
        private fun selected(context: android.content.Context) = java.io.File(context.filesDir, "local-queued-home.image")

        /** Call only for a manual action, under WallpaperWorkCoordinator. */
        suspend fun rememberSelection(context: android.content.Context) {
            if (!BuildConfig.COMFER_LAYOUT_SYNC ||
                com.jeerovan.comfer.data.ComferDatabase.get(context).placementDao().current() == null) return
            val path = requireNotNull(PreferenceManager.snapshotForBackup()[PreferenceManager.PREF_BACKGROUND_IMAGE])
            val file = java.io.File(path).canonicalFile
            require(file.parentFile == context.filesDir.canonicalFile && file.length() in 1..MAX_BYTES.toLong())
            val temp = java.io.File.createTempFile("local-selection-", ".image", context.filesDir)
            try {
                file.inputStream().use { input ->
                    temp.outputStream().use { out -> input.copyTo(out); out.fd.sync() }
                }
                check(temp.renameTo(selected(context)))
                (context.applicationContext as? ComferApp)?.requestHomeEditSync()
            } finally { temp.delete() }
        }

        fun selection(context: android.content.Context): String? =
            selected(context).takeIf { it.isFile }?.let { com.jeerovan.comfer.spatial.sha256(it) }

        fun selectedPreferences(context: android.content.Context) =
            mapOf(PreferenceManager.PREF_BACKGROUND_IMAGE to selected(context).absolutePath)

        fun acknowledgeSelection(context: android.content.Context, edit: String) {
            if (selection(context) == edit) check(selected(context).delete())
        }

        private const val MAX_CIPHER = 64 * 1024 * 1024
        const val MAX_BYTES = MAX_CIPHER - 40 // XChaCha nonce and authentication tag

        private fun context(scope: EnrollmentScope, id: String) =
            EnrollmentCrypto.tuple("comfer", 1, "launcher-wallpaper", scope.account, scope.generation, id, 1)

        fun seal(scope: EnrollmentScope, image: ByteArray, stage: (String, ByteArray) -> Unit): LauncherWallpaper {
            require(image.size in 1..MAX_BYTES)
            val id = UUID.randomUUID().toString()
            val key = EnrollmentCrypto.fresh()
            try {
                val ciphertext = XChaCha20Poly1305(key).encrypt(image, context(scope, id))
                val ref = LauncherWallpaper(id, EnrollmentCrypto.encode(key), ciphertext.size, EnrollmentCrypto.hex(ciphertext))
                stage(id, ciphertext)
                return ref
            } finally { key.fill(0) }
        }
    }
}
