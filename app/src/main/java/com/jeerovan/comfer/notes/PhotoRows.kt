package com.jeerovan.comfer.notes

import android.util.Base64
import java.security.MessageDigest
import java.util.UUID

/** Stored only inside a sealed parent. The database indexes opaque asset IDs. */
private const val PHOTO_REF = "photo-v1:"
private fun digest(bytes: ByteArray) =
    Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes), Base64.NO_WRAP)

internal class PhotoRows(private val dao: NotesDao, private val cipher: NotesCipher) {
    fun isReference(image: NoteImage) = image.jpeg.startsWith(PHOTO_REF)

    private fun identity(kind: String, owner: String, token: String) =
        "Comfer Notes 1:$kind-photo:${owner.length}:$owner:$token"

    suspend fun open(content: NoteContent, kind: String, owner: String, protected: Boolean): NoteContent {
        if (content.images.none(::isReference)) return content
        return content.copy(images = content.images.map { image ->
            if (!image.jpeg.startsWith(PHOTO_REF)) return@map image
            val token = image.jpeg.removePrefix(PHOTO_REF).substringBefore(':')
            val row = requireNotNull(dao.photo(token)) { "A saved note photo is missing" }
            check(if (kind == "note") row.noteId == owner && row.draftId == null else row.draftId == owner && row.noteId == null)
            val bytes = cipher.open(row.payload, identity(kind, owner, token), protected)
            try {
                check(image.jpeg == "$PHOTO_REF$token:${digest(bytes)}")
                image.copy(jpeg = bytes.toString(Charsets.UTF_8))
            } finally { bytes.fill(0) }
        })
    }

    // The caller owns a Room transaction. Insert the parent before its children
    // and retain the previous revision's children until the replacement succeeds.
    suspend fun write(content: NoteContent, kind: String, owner: String, protected: Boolean,
                      previous: NoteContent?, writeParent: suspend (NoteContent) -> Unit) {
        val old = previous?.images.orEmpty().associateBy { it.id }
        val added = mutableListOf<NotePhotoRow>()
        val retained = mutableSetOf<String>()
        val packed = content.copy(images = content.images.map { image ->
            val bytes = image.jpeg.toByteArray(Charsets.UTF_8)
            try {
                val hash = digest(bytes)
                val prior = old[image.id]?.jpeg.orEmpty()
                if (prior.startsWith(PHOTO_REF) && prior.substringAfterLast(':') == hash) {
                    retained += prior.removePrefix(PHOTO_REF).substringBefore(':')
                    image.copy(jpeg = prior)
                } else {
                    val token = UUID.randomUUID().toString()
                    val encrypted = cipher.seal(bytes, identity(kind, owner, token), protected)
                    added += NotePhotoRow(token, owner.takeIf { kind == "note" }, owner.takeIf { kind == "draft" }, encrypted)
                    retained += token
                    image.copy(jpeg = "$PHOTO_REF$token:$hash")
                }
            } finally { bytes.fill(0) }
        })
        writeParent(packed)
        for (row in added) dao.addPhoto(row)
        val current = if (kind == "note") dao.notePhotoIds(owner) else dao.draftPhotoIds(owner)
        for (token in current) if (token !in retained) dao.deletePhoto(token)
    }
}
