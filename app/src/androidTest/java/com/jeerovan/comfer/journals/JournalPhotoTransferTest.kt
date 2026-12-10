package com.jeerovan.comfer.journals

import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.EnrollmentCrypto
import com.jeerovan.comfer.EnrollmentScope
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class JournalPhotoTransferTest {
    @Test fun confirmedCaptureAndEncryptedPhotoRoundTripWithCompanion() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val fixture = instrumentation.context.assets.open("companion-journal-photo.json")
            .bufferedReader().use { JSONObject(it.readText()) }
        val c = EnrollmentCrypto
        val key = ByteArray(32) { it.toByte() } // Public fixture key
        val scope = EnrollmentScope("test","journal-fixture","qa",null)
        val op = "d6d599e4-692d-4538-abb9-0758e4983559"
        val packet = fixture.getJSONObject("member")
        val ciphertext = android.util.Base64.decode(fixture.getString("photo"),android.util.Base64.DEFAULT)
        val fromMac = c.openJournalRevision(scope,packet,op,0,key,key,photo=ciphertext)
        assertEquals("Companion photo",fromMac.document.getString("text"))
        val jpeg = requireNotNull(fromMac.photo)
        assertEquals(fixture.getString("jpegSha256"),c.hex(jpeg))
        assertThrows(IllegalArgumentException::class.java) { c.openJournalText(scope,packet,op,0,key,key) }
        val corrupt = ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) { c.openJournalRevision(scope,packet,op,0,key,key,photo=corrupt) }

        val path = File(context.cacheDir,"qa-photo-${UUID.randomUUID()}.db")
        val db = JournalDatabase.open(context,path.absolutePath)
        val media = JournalMedia(context)
        val image = "${UUID.randomUUID()}.jpg"
        try {
            media.write(image,jpeg,false)
            val store = JournalStore(db)
            val draft = store.saveDraft(store.ensureDraft().copy(image=image))
            val held = store.speech(draft,UUID.randomUUID().toString(),0,"Launcher","photo",true,true)!!
            assertNull(store.cloudRevision(held.id))
            val confirmed = store.saveEdit(held,held.text,held.image)
            val revision = requireNotNull(store.cloudRevision(confirmed.id))
            lateinit var frozen: JSONObject
            val outgoing = c.journalMember(scope,revision,revision.localChange!!.mutationId,op,0,key,key,
                preparePhoto = { source ->
                    frozen = c.sealJournalPhoto(scope,media.read(source),key)
                    frozen.getJSONObject("descriptor")
                })
            val bytes = c.decode(frozen.getString("bytes"),frozen.getJSONObject("descriptor").getInt("size"))
            val reopened = c.openJournalRevision(scope,outgoing,op,0,key,key,photo=bytes)
            assertEquals(confirmed.text,reopened.document.getString("text"))
            assertEquals(confirmed.day,reopened.document.getLong("day"))
            assertArrayEquals(jpeg,reopened.photo)
            if (InstrumentationRegistry.getArguments().getString("exportSyntheticJournalPhoto") == "true") {
                File(context.cacheDir,"qa-journal-photo.json").writeText(outgoing.toString())
                File(context.cacheDir,"qa-journal-photo.bin").writeBytes(bytes)
            }
        } finally {
            db.close()
            context.deleteDatabase(path.absolutePath)
            media.file(image).delete()
        }
    }
}
