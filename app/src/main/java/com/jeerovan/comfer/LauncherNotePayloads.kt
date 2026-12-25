package com.jeerovan.comfer

import android.content.Context
import android.util.AtomicFile
import com.jeerovan.comfer.notes.canonicalNoteId
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Ciphertext stays under the enrollment prefix so installation-loss cleanup also erases partial transfers. */
internal class LauncherNotePayloads(
    private val context: Context, private val slot: String, private val scope: EnrollmentScope,
    private val guard: () -> Unit, private val control: (String, JSONObject) -> JSONObject,
    private val get: (String, Int, Int) -> ByteArray, private val put: (String, Int, ByteArray) -> JSONObject,
    private val purpose: String = "entity-payload",
) {
    init { require(purpose in setOf("entity-payload","journal-photo","journal-payload","launcher-wallpaper")) }
    private val prefix = when (purpose) {
        "entity-payload" -> "$slot.note.payload"
        "launcher-wallpaper" -> "$slot.layout.wallpaper"
        else -> "$slot.note.$purpose"
    }
    private val partSize = 5 * 1024 * 1024
    private fun path(id: String, suffix: String): File {
        require(canonicalNoteId(id))
        return File(context.noBackupFilesDir, "$prefix.$id.$suffix")
    }
    // Called while the authored note's Room transaction is freezing the operation.
    fun stage(bytes: ByteArray): String = stageObject(bytes, UUID.randomUUID().toString())

    fun stageObject(bytes: ByteArray, id: String): String {
        writeStagedPayload(path(id, "out"), bytes)
        return id
    }
    private fun call(route: String, data: JSONObject): JSONObject {
        guard()
        return control("objects/$route", data.put("version", 1).put("generation", scope.generation)).also { guard() }
    }
    private fun transfer(box: JSONObject, upload: Boolean, work: (String, JSONObject, Int, Int) -> Unit) {
        val id = box.getString("payloadObject")
        val size = box.getString("ciphertextSize").toInt()
        val digest = box.getString("ciphertextSha256")
        require(canonicalNoteId(id) && size in 16..64*1024*1024 && digest.matches(Regex("[0-9a-f]{64}")))
        val direction = if (upload) "upload" else "download"
        val meta = BillingSessionFile(context, path(id, direction).name, slot)
        val count = (size + partSize - 1) / partSize
        for (attempt in 0..1) {
            guard()
            val lease = synchronized(InstallationLossWatch) {
                guard()
                meta.read()?.getString("lease") ?: UUID.randomUUID().toString().also { meta.write(JSONObject().put("lease",it)) }
            }
            val query = JSONObject().put("direction",direction).put("leaseId",lease).put("objectId",id)
            if (upload) query.put("purpose",purpose).put("keyEpoch",1)
                .put("ciphertextSize",size.toString()).put("ciphertextSha256",digest)
            try {
                val response = try { call("leases", query) } catch (e: BillingResponse) {
                    if (upload || e.status!=429 || e.reason!="object_transfer_limit") throw e
                    query.remove("leaseId")
                    call("leases",query.put("resume",true))
                }
                val active = response.getString("leaseId")
                require(if (query.optBoolean("resume")) canonicalNoteId(active) else active==lease)
                require(response.getString("direction")==direction && response.getString("objectId")==id &&
                    response.getString("generation")==scope.generation && response.getString("purpose")==purpose &&
                    response.getInt("keyEpoch")==1 && response.getString("ciphertextSize")==size.toString() &&
                    response.getString("ciphertextSha256")==digest && response.getInt("partCount")==count &&
                    response.getInt("partBytes")==partSize)
                work(active,response,size,count)
                return
            } catch (e: BillingResponse) {
                if (attempt!=0 || e.reason !in setOf("object_transfer_unknown","object_transfer_expired","object_transfer_uncertain")) throw e
                if (e.reason=="object_transfer_uncertain") call("abort",JSONObject().put("leaseId",lease))
                synchronized(InstallationLossWatch) { guard(); meta.clear() }
            }
        }
    }
    fun upload(box: JSONObject) {
        val id = box.getString("payloadObject")
        transfer(box,true) { lease, response, size, count ->
            if (response.getString("state")=="finalized") return@transfer
            val received=response.getJSONArray("uploadedParts")
            val done=(0 until received.length()).map { received.getInt(it).also { n -> require(n in 1..count) } }.toSet()
            RandomAccessFile(path(id,"out"),"r").use { input ->
                require(input.length()==size.toLong())
                for (n in 1..count) {
                    if (n in done) continue
                    guard()
                    val start=(n-1)*partSize
                    input.seek(start.toLong())
                    val part=ByteArray(minOf(partSize,size-start))
                    input.readFully(part)
                    val ack=put(lease,n,part)
                    require(ack.getBoolean("uploaded") && ack.getString("leaseId")==lease &&
                        ack.getInt("partNumber")==n && ack.getString("ciphertextPartSha256")==EnrollmentCrypto.hex(part))
                }
            }
            val final=call("finalize",JSONObject().put("leaseId",lease))
            require(final.getBoolean("finalized") && final.getString("objectId")==id && final.getString("generation")==scope.generation &&
                final.getString("purpose")==purpose && final.getInt("keyEpoch")==1 &&
                final.getString("ciphertextSize")==size.toString() && final.getString("ciphertextSha256")==box.getString("ciphertextSha256"))
        }
    }
    fun acknowledged(box: JSONObject, creation: Boolean) {
        if (!box.has("payloadObject")) return
        val id=box.getString("payloadObject")
        BillingSessionFile(context,path(id,"upload").name,slot).clear()
        // The original publication link reopens its frozen document to reconcile
        // a restored database. Later edits have no such local link.
        if (!creation) AtomicFile(path(id,"out")).delete()
    }
    fun read(box: JSONObject): ByteArray {
        guard()
        val id=box.getString("payloadObject")
        val local=path(id,"out")
        if(local.isFile) {
            require(local.length()==box.getString("ciphertextSize").toLong())
            return local.readBytes()
        }
        // Restoring a snapshot can reopen the same immutable body for verification,
        // also after process death. Keep one ciphertext per owner and generation.
        val size = box.getString("ciphertextSize").toInt()
        val digest = box.getString("ciphertextSha256")
        require(size in 16..64*1024*1024 && digest.matches(Regex("[0-9a-f]{64}")))
        val recent = File(context.noBackupFilesDir, "$prefix.last-read")
        if (recent.length() == size.toLong()) {
            val cached = try { recent.readBytes() } catch (_: java.io.FileNotFoundException) { null }
            if (cached != null && cached.size == size && EnrollmentCrypto.hex(cached) == digest) {
                guard()
                return cached
            }
        }
        val partial=path(id,"part")
        transfer(box,false) { lease, _, size, _ ->
            val output=synchronized(InstallationLossWatch) { guard(); RandomAccessFile(partial,"rw") }
            output.use {
                var offset=it.length()
                if(offset!=size.toLong()) {
                    offset=if(offset>size) 0 else offset/partSize*partSize
                    it.setLength(offset)
                }
                it.seek(offset)
                while(offset<size) {
                    guard()
                    val length=minOf(partSize.toLong(),size-offset).toInt()
                    val bytes=get(lease,(offset/partSize).toInt()+1,length)
                    guard()
                    require(bytes.size==length)
                    it.write(bytes)
                    it.fd.sync()
                    offset+=length
                }
            }
        }
        guard()
        val bytes=partial.readBytes()
        if(EnrollmentCrypto.hex(bytes)!=box.getString("ciphertextSha256")) {
            partial.delete()
            error("Encrypted note digest mismatch")
        }
        synchronized(InstallationLossWatch) {
            guard()
            // The two paths share a directory. A successful rename replaces the
            // previous cache atomically; caching is optional if storage is full.
            if (!partial.renameTo(recent)) partial.delete()
            BillingSessionFile(context,path(id,"download").name,slot).clear()
        }
        return bytes
    }
}

internal fun writeStagedPayload(target: File, bytes: ByteArray) {
    val file = AtomicFile(target)
    val output = file.startWrite()
    try { output.write(bytes); file.finishWrite(output) }
    catch (e: Exception) { file.failWrite(output); throw e }
}
