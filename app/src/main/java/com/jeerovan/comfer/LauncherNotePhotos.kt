package com.jeerovan.comfer

import android.content.Context
import android.util.Base64
import com.jeerovan.comfer.notes.NoteImage
import com.jeerovan.comfer.notes.canonicalNoteId
import org.json.JSONObject
import java.util.UUID

/** A pending object keeps its immutable ciphertext and lease across process death.
 * Only encrypted metadata is kept once B2 has confirmed the bytes. */
internal class LauncherNotePhotos(
    private val context:Context, private val slot:String, private val scope:EnrollmentScope,
    private val master:ByteArray, private val guard:()->Unit,
    private val control:(String,JSONObject)->JSONObject,
    private val put:(String,ByteArray)->JSONObject,
) {
    private val crypto=EnrollmentCrypto
    private fun file(suffix:String)=BillingSessionFile(context,"$slot.note.photo.$suffix",slot)
    private fun locator(id:String,bytes:ByteArray)=file("local."+crypto.hex(crypto.tuple(id,crypto.hex(bytes))))
    private fun save(action:()->Unit)=synchronized(InstallationLossWatch) { guard(); action() }

    fun received(desc:JSONObject,plain:ByteArray) = save {
        val id=desc.getString("objectId")
        file(id).write(JSONObject().put("descriptor",desc).put("ready",true))
        locator(id,plain).write(JSONObject().put("id",id))
    }

    /** Match against a descriptor previously authenticated for these exact local
     * bytes. This only reuses local media after the current signed head was opened. */
    fun existing(desc:JSONObject,images:List<NoteImage>):NoteImage? {
        guard()
        val objectId=desc.getString("objectId")
        if(!canonicalNoteId(objectId) || file(objectId).read()?.getJSONObject("descriptor")?.toString()!=desc.toString()) return null
        for(image in images) {
            val plain=Base64.decode(image.jpeg,Base64.DEFAULT)
            try {
                if(locator(image.id,plain).read()?.getString("id")==objectId) return image
            } finally { plain.fill(0) }
        }
        return null
    }

    fun stage(image:NoteImage):JSONObject {
        val plain=Base64.decode(image.jpeg,Base64.DEFAULT)
        try {
            var descriptor:JSONObject?=null
            save {
                val index=locator(image.id,plain)
                val id=index.read()?.getString("id")
                descriptor=id?.let { file(it).read()?.getJSONObject("descriptor") }
                if(descriptor==null) {
                    val value=crypto.sealPhoto(scope,plain,master).put("lease",UUID.randomUUID().toString())
                    val desc=value.getJSONObject("descriptor")
                    val objectId=desc.getString("objectId")
                    file(objectId).write(value)
                    index.write(JSONObject().put("id",objectId))
                    descriptor=desc
                }
            }
            return requireNotNull(descriptor)
        } finally { plain.fill(0) }
    }

    fun upload(id:String) {
        guard()
        require(canonicalNoteId(id))
        val record=file(id)
        val state=requireNotNull(record.read())
        if(state.optBoolean("ready")) return
        val desc=state.getJSONObject("descriptor")
        require(desc.getString("objectId")==id)
        val size=desc.getInt("size")
        val bytes=crypto.decode(state.getString("bytes"),size)
        val hash=desc.getString("sha256")
        require(size in 17..300016 && crypto.hex(bytes)==hash)
        fun request(path:String,body:JSONObject):JSONObject {
            guard()
            return control("objects/"+path,body.put("version",1).put("generation",scope.generation)).also { guard() }
        }
        try {
            for(attempt in 0..1) {
                val lease=state.getString("lease")
                try {
                    val reply=request("leases",JSONObject().put("leaseId",lease).put("direction","upload")
                        .put("notePhotoVersion",2).put("objectId",id).put("purpose","media").put("keyEpoch",1)
                        .put("ciphertextSize",size.toString()).put("ciphertextSha256",hash))
                    fun checkObject(r:JSONObject) {
                        check(r.getString("generation")==scope.generation && r.getString("objectId")==id &&
                            r.getString("purpose")=="media" && r.getInt("keyEpoch")==1 &&
                            r.getString("ciphertextSize")==size.toString() && r.getString("ciphertextSha256")==hash)
                    }
                    checkObject(reply)
                    check(reply.getString("leaseId")==lease && reply.getString("direction")=="upload" &&
                        reply.getInt("partCount")==1 && reply.getInt("partBytes")==5*1024*1024)
                    if(reply.getString("state")!="finalized") {
                        val parts=reply.getJSONArray("uploadedParts")
                        if(parts.length()==0) {
                            val ack=put(lease,bytes)
                            check(ack.getBoolean("uploaded") && ack.getString("leaseId")==lease &&
                                ack.getInt("partNumber")==1 && ack.getString("ciphertextPartSha256")==hash)
                        } else check(parts.length()==1 && parts.getInt(0)==1)
                        val result=request("finalize",JSONObject().put("leaseId",lease))
                        checkObject(result)
                        check(result.getBoolean("finalized"))
                    }
                    save { record.write(JSONObject().put("descriptor",desc).put("ready",true)) }
                    return
                } catch(e:BillingResponse) {
                    if(attempt!=0 || e.reason !in setOf("object_transfer_expired","object_transfer_uncertain")) throw e
                    if(e.reason=="object_transfer_uncertain") request("abort",JSONObject().put("leaseId",lease))
                    save { record.write(state.put("lease",UUID.randomUUID().toString())) }
                }
            }
        } finally { bytes.fill(0) }
    }
}
