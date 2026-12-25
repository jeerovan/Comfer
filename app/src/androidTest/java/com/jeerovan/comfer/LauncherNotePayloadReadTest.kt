package com.jeerovan.comfer

import androidx.room.Room
import com.jeerovan.comfer.notes.*
import kotlinx.coroutines.runBlocking
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class LauncherNotePayloadReadTest {
    @Test fun relockedOutboxKeepsTheFirstOperationAndOnlyTheLatestSuccessor() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val slot = "qa-note-out-" + UUID.randomUUID()
        val scope = EnrollmentScope("fixture", "account", "generation", null)
        val keys = NotesStorageTest.TestCipher()
        val master = ByteArray(32) { it.toByte() }
        val identity = ByteArray(32) { (it+1).toByte() }
        val outbox = ProtectedNoteOutbox(context,slot)
        fun database() = Room.databaseBuilder(context, NotesDatabase::class.java, slot).build()
        var db = database()
        var store = NotesStore(db,keys)
        fun text(i: Int) = "confirmed-$i " + "a".repeat(310_000)
        val folder = context.noBackupFilesDir
        fun staged() = folder.listFiles().orEmpty().filter { it.name.startsWith("$slot.note.payload.") && it.name.endsWith(".out") }
        try {
            NotesSession.authorize()
            val id = runBlocking {
                store.initialize()
                store.preferences(store.preferences().copy(moduleLocked=true))
                var draft = store.newDraft(creationScope=slot)
                repeat(3) { i ->
                    val edited = draft.note.copy(content=NoteContent(text=text(i)))
                    draft = store.commit(store.saveDraft(draft.copy(note=edited)),creationScope=slot)
                    outbox.change(store,draft.note.id) { stage ->
                        store.freezeProtectedPublication(slot,draft.note.id) { note,edit,base ->
                            protectedPublication(scope,note,edit,base,master,identity,emptyMap(),stage)
                        }
                    }
                }
                draft.note.id
            }
            assertEquals(2,staged().size)
            NotesSession.lock()
            db.close()
            db = database()
            store = NotesStore(db,keys)
            val sent = mutableListOf<ByteArray>()
            lateinit var response: JSONObject
            val sender = LauncherNotePayloads(context,slot,scope,{ check(!NotesSession.unlocked()) },
                { route,body ->
                    when (route) {
                        "objects/leases" -> response = JSONObject(body.toString()).put("state","staging").put("partCount",1)
                            .put("partBytes",5*1024*1024).put("uploadedParts",org.json.JSONArray())
                        "objects/finalize" -> response.put("finalized",true)
                        else -> error(route)
                    }
                    response
                }, { _,_,_ -> error("No download expected") }, { lease,n,bytes ->
                    sent += bytes
                    JSONObject().put("leaseId",lease).put("partNumber",n).put("uploaded",true)
                        .put("ciphertextPartSha256",EnrollmentCrypto.hex(bytes))
                })
            for (i in listOf(0,2)) {
                val packet = runBlocking { requireNotNull(store.preparedProtectedNote(slot,id)) }
                val body = JSONObject(packet.body)
                val member = body.getJSONArray("members").getJSONObject(0)
                val box = member.getJSONObject("envelope")
                sender.upload(box)
                val remote = EnrollmentCrypto.openAuthoredNote(scope,member.getString("id"),
                    body.getString("operationId"),packet.base,box,master,identity,readPayload={ sent.last() })
                assertTrue(remote.note.content.text == text(i))
                runBlocking { store.acknowledgePreparedNote(slot,packet,packet.base+1) }
                sender.acknowledged(box,packet.base==0L)
            }
            assertEquals(2,sent.size)
            assertEquals(1,staged().size) // The creation link still needs its frozen body.
            assertNull(runBlocking { store.preparedProtectedNote(slot,id) })
            assertFalse(NotesSession.unlocked())
        } finally {
            NotesSession.lock()
            db.close()
            context.deleteDatabase(slot)
            folder.listFiles().orEmpty().filter { it.name.startsWith("$slot.note.payload.") }.forEach { it.delete() }
        }
    }

    @Test fun lockedBodiesSurviveDatabaseReopenAndApplyWithoutTheDownloadCache() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun uuid() = UUID.randomUUID().toString()
        val name = "qa-body-" + uuid()
        val scope = EnrollmentScope("fixture", uuid(), uuid(), null)
        val cipher = NotesStorageTest.TestCipher()
        val master = ByteArray(32) { it.toByte() }
        val identity = ByteArray(32) { (it+1).toByte() }
        fun database() = Room.databaseBuilder(context, NotesDatabase::class.java, name).build()
        var db = database()
        var notes = NotesStore(db,cipher)
        val rows = mutableListOf<Pair<NoteDiscovery,String>>()
        fun text(index: Int) = "Body $index " + ('A'+index).toString().repeat(2_200_000)
        fun apply(row: NoteDiscovery) = applyProtectedDiscovery(notes,row,scope,master,identity) { _,_ ->
            error("No photos expected")
        }
        try {
            NotesSession.authorize()
            runBlocking {
                notes.initialize()
                notes.preferences(notes.preferences().copy(moduleLocked=true))
            }
            NotesSession.lock()
            repeat(2) { index ->
                val op = uuid()
                val note = Note(content=NoteContent(text=text(index)))
                lateinit var bytes: ByteArray
                val member = EnrollmentCrypto.newNoteMember(scope,note,uuid(),op,master,identity,
                    storePayload={ bytes=it.copyOf(); uuid() }).put("revision","1").put("operationId",op)
                val row = NoteDiscovery(name,member.getString("id"),1,op,member.toString())
                rows.add(row to note.id)
                fun stage(read: (JSONObject) -> ByteArray) = stageProtectedDiscovery(
                    notes,row,null,true,{ action -> runBlocking { action() } },read
                ) { error("A body object is not a photo") }
                assertThrows(IllegalArgumentException::class.java) {
                    stage { bytes.copyOf().also { it[0]=(it[0]+1).toByte() } }
                }
                // Feed entries and bootstrap heads serialize the same immutable operation
                // differently. The checkpoint retry must still repair the interrupted body.
                val replay = JSONObject(member.toString()).apply { remove("operationId") }
                stageProtectedDiscovery(notes,row.copy(member=replay.toString()),null,true,
                    { action -> runBlocking { action() } },{ bytes.copyOf() }) { error("Unexpected photo") }
                stage { error("Replay should reuse the verified ciphertext") }
                assertFalse(NotesSession.unlocked())
            }
            db.close()
            db = database()
            notes = NotesStore(db,cipher)
            assertThrows(NotesLocked::class.java) { runBlocking { notes.initialize() } }
            assertThrows(NotesLocked::class.java) { apply(rows.first().first) }
            NotesSession.authorize()
            runBlocking { notes.initialize() }
            for ((index,pair) in rows.withIndex()) {
                val (row,id) = pair
                apply(row)
                runBlocking {
                    assertTrue(notes.note(id)?.content?.text == text(index))
                    assertNull(notes.dao.discovery(name,row.wireId))
                }
            }
            db.openHelper.readableDatabase.query("SELECT count(*) FROM note_discovery_photos").use {
                assertTrue(it.moveToFirst())
                assertEquals(0,it.getInt(0))
            }
        } finally {
            NotesSession.lock()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun interruptedPhotoKeepsTheLargeBodyPrivateUntilTheWholeNoteIsReady() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun uuid() = UUID.randomUUID().toString()
        val slot = "qa-mixed-" + uuid()
        val scope = EnrollmentScope("fixture",uuid(),uuid(),null)
        val master = ByteArray(32) { it.toByte() }
        val identity = ByteArray(32) { (it+1).toByte() }
        val delegate = NotesStorageTest.TestCipher()
        val protectedWrites = mutableSetOf<String>()
        val cipher = object : NotesCipher by delegate {
            override fun seal(bytes: ByteArray, identity: String, protected: Boolean): ByteArray {
                if (protected) protectedWrites.add(identity.substringAfter(':').substringBefore(':'))
                return delegate.seal(bytes,identity,protected)
            }
        }
        fun database() = Room.databaseBuilder(context,NotesDatabase::class.java,slot).build()
        var db = database()
        var notes = NotesStore(db,cipher)
        val bitmap = android.graphics.Bitmap.createBitmap(3,2,android.graphics.Bitmap.Config.ARGB_8888)
        val plain = java.io.ByteArrayOutputStream().use { stream ->
            bitmap.eraseColor(android.graphics.Color.GRAY)
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,90,stream))
            bitmap.recycle()
            stream.toByteArray()
        }
        val sealed = EnrollmentCrypto.sealPhoto(scope,plain,master)
        val descriptor = sealed.getJSONObject("descriptor")
        val photoId = descriptor.getString("objectId")
        val image = NoteImage(jpeg=android.util.Base64.encodeToString(plain,android.util.Base64.NO_WRAP),
            width=3,height=2,offset=12)
        val source = Note(content=NoteContent(text="Railway trip " + "x".repeat(310_000),images=listOf(image)))
        lateinit var body: ByteArray
        val packet = JSONObject(requireNotNull(protectedPublication(scope,source,NoteEdit.now(),0,
            master,identity,mapOf(image.id to (image.jpeg to descriptor))) { body=it.copyOf(); uuid() }))
        assertEquals(1,packet.getInt("notePayloadVersion"))
        assertEquals(2,packet.getInt("notePhotoVersion"))
        val member = packet.getJSONArray("members").getJSONObject(0).put("revision","1")
        val row = NoteDiscovery(slot,member.getString("id"),1,packet.getString("operationId"),member.toString())
        var reads = 0
        fun receive(interrupt: Boolean) = stageProtectedDiscovery(
            notes,row,null,true,{ action -> runBlocking { action() } },{ reads++; body.copyOf() }
        ) { id ->
            assertEquals(photoId,id)
            if (interrupt) throw java.io.IOException("Interrupted photo")
            EnrollmentCrypto.decode(sealed.getString("bytes"),descriptor.getInt("size"))
        }
        fun open() = applyProtectedDiscovery(notes,row,scope,master,identity) { desc,bytes ->
            val decoded = EnrollmentCrypto.openPhoto(scope,desc,bytes,master)
            assertArrayEquals(plain,decoded)
            image.copy(id=desc.getString("objectId"),offset=null)
        }
        try {
            NotesSession.authorize()
            runBlocking {
                notes.initialize()
                notes.preferences(notes.preferences().copy(moduleLocked=true))
            }
            NotesSession.lock()
            assertThrows(java.io.IOException::class.java) { receive(true) }
            NotesSession.authorize()
            open()
            assertNull(runBlocking { notes.note(source.id) })
            NotesSession.lock()
            db.close()
            db=database()
            notes=NotesStore(db,cipher)
            receive(false)
            assertEquals(1,reads)
            assertThrows(NotesLocked::class.java) { open() }
            NotesSession.authorize()
            runBlocking { notes.initialize() }
            open()
            val received = runBlocking { requireNotNull(notes.note(source.id)) }
            assertTrue(received.content.text==source.content.text)
            val stored=received.content.images.single()
            assertEquals(image.offset,stored.offset)
            assertEquals(image.jpeg,stored.jpeg)
            // The decoded item flag represents legacy per-note protection. The module
            // lock is local and must protect both persisted rows without changing it.
            assertFalse(received.protected)
            assertTrue(runBlocking { requireNotNull(notes.dao.note(source.id)).protected })
            assertTrue(protectedWrites.containsAll(setOf("note","note-photo")))
            assertNull(runBlocking { notes.dao.discovery(slot,row.wireId) })
            NotesSession.lock()
            assertThrows(NotesLocked::class.java) { runBlocking { notes.note(source.id) } }
        } finally {
            NotesSession.lock()
            db.close()
            context.deleteDatabase(slot)
        }
    }

    @Test fun journalPhotoRelockedDuringDownloadResumesAtTheFirstUncommittedPart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val slot = "qa-journal-transfer-" + UUID.randomUUID()
        val scope = EnrollmentScope("fixture", "account", "generation", null)
        val id = UUID.randomUUID().toString()
        val partSize = 5 * 1024 * 1024
        val bytes = ByteArray(partSize + 37) { (it % 251).toByte() }
        val box = JSONObject().put("payloadObject", id)
            .put("ciphertextSize", bytes.size.toString())
            .put("ciphertextSha256", EnrollmentCrypto.hex(bytes))
        val requested = mutableListOf<Int>()
        val leases = mutableListOf<String>()
        var unlocked = true
        var interrupt = true
        fun reader() = LauncherNotePayloads(context, slot, scope, { check(unlocked) },
            { route, body ->
                assertEquals("objects/leases", route)
                leases += body.getString("leaseId")
                JSONObject(body.toString()).put("purpose", "journal-photo")
                    .put("keyEpoch", 1).put("partCount", 2).put("partBytes", partSize)
                    .put("ciphertextSize", bytes.size.toString())
                    .put("ciphertextSha256", box.getString("ciphertextSha256"))
            }, { _, part, length ->
                requested += part
                if (part == 2 && interrupt) unlocked = false
                val start = (part - 1) * partSize
                bytes.copyOfRange(start, start + length)
            }, { _, _, _ -> error("Unexpected upload") }, purpose = "journal-photo")
        val directory = context.noBackupFilesDir
        val partial = java.io.File(directory, "$slot.note.journal-photo.$id.part")
        val complete = java.io.File(directory, "$slot.note.journal-photo.last-read")
        try {
            assertThrows(IllegalStateException::class.java) { reader().read(box) }
            assertEquals(partSize.toLong(), partial.length())
            assertFalse(complete.exists())
            assertThrows(IllegalStateException::class.java) { reader().read(box) }
            assertEquals(listOf(1, 2), requested)
            assertEquals(1, leases.size)
            interrupt = false
            unlocked = true
            assertArrayEquals(bytes, reader().read(box))
            assertEquals(listOf(1, 2, 2), requested)
            assertEquals(2, leases.size)
            assertEquals(leases.first(), leases.last())
            assertFalse(partial.exists())
            assertTrue(complete.isFile)
        } finally {
            directory.listFiles().orEmpty().filter { it.name.startsWith("$slot.") }.forEach { it.delete() }
            java.security.KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (containsAlias(slot)) deleteEntry(slot)
            }
        }
    }

    @Test fun aRestartReusesVerifiedBytesAndStillChecksAccessAndIntegrity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun uuid() = UUID.randomUUID().toString()
        val slot = "qa-restore-" + uuid()
        val scope = EnrollmentScope(uuid(), uuid(), uuid(), null)
        val data = ByteArray(4096) { (it % 251).toByte() }
        val box = JSONObject().put("payloadObject", uuid())
            .put("ciphertextSize", data.size.toString()).put("ciphertextSha256", EnrollmentCrypto.hex(data))
        var fetched = 0
        var checked = 0
        var allowed = true
        fun reader() = LauncherNotePayloads(context, slot, scope, { checked++; check(allowed) },
            { route, body ->
                assertEquals("objects/leases", route)
                JSONObject(body.toString()).put("purpose", "entity-payload")
                    .put("keyEpoch",1).put("partCount",1).put("partBytes", 5*1024*1024)
                    .put("ciphertextSize",box.getString("ciphertextSize"))
                    .put("ciphertextSha256",box.getString("ciphertextSha256"))
            }, { _, _, _ -> fetched++; data.copyOf() }, { _, _, _ -> error("unexpected upload") })
        try {
            assertArrayEquals(data, reader().read(box))
            assertEquals(1, fetched)
            val before = checked
            assertArrayEquals(data, reader().read(box))
            assertTrue(checked > before)
            assertEquals("A restarted reader fetched an unchanged object again", 1, fetched)
            allowed = false
            assertThrows(IllegalStateException::class.java) { reader().read(box) }
            allowed = true
            val cache = java.io.File(context.noBackupFilesDir, "$slot.note.payload.last-read")
            cache.writeBytes(data.reversedArray())
            assertArrayEquals(data, reader().read(box))
            assertEquals("Corrupt ciphertext must be fetched again", 2, fetched)
        } finally {
            context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.startsWith(slot+".") }.forEach { it.delete() }
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); if (containsAlias(slot)) deleteEntry(slot) }
        }
    }
}
