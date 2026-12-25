package com.jeerovan.comfer

import com.jeerovan.comfer.notes.Note
import com.jeerovan.comfer.journals.JournalCloudRevision
import com.jeerovan.comfer.notes.NoteEdit
import com.jeerovan.comfer.notes.canonicalNoteId
import com.jeerovan.comfer.notes.hasSupportedSyncContent
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.XChaCha20Poly1305
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/** Version-one wire primitives shared with the Flutter enrollment client. */
internal class PlainNoteTooLarge : IllegalArgumentException()

internal object EnrollmentCrypto {
    private val random = SecureRandom()
    private val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    fun fresh() = ByteArray(32).also(random::nextBytes)
    fun encode(bytes: ByteArray) = base64.encode(bytes)
    fun decode(value: String, length: Int): ByteArray =
        base64.decode(value).also { require(it.size == length && encode(it) == value) }
    fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    fun hex(bytes: ByteArray) = digest(bytes).joinToString("") { "%02x".format(java.util.Locale.ROOT,it) }
    fun tuple(vararg fields: Any): ByteArray = JsonArray(fields.map {
        when (it) {
            is JsonArray -> it
            is Int -> JsonPrimitive(it)
            is String -> JsonPrimitive(it)
            else -> error("Unsupported tuple value")
        }
    }).toString().toByteArray(Charsets.UTF_8)
    private fun hmac(key: ByteArray, message: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key,"HmacSHA256"))
        doFinal(message)
    }
    fun derive(input: ByteArray, account: String, role: String): ByteArray {
        val prk = hmac(digest(tuple("comfer",1,"hkdf-salt",account)),input)
        return try { hmac(prk,tuple("comfer",1,"derive",role,account) + 1.toByte()) } finally { prk.fill(0) }
    }
    fun publicKey(seed: ByteArray) = encode(Ed25519Sign.KeyPair.newKeyPairFromSeed(seed).publicKey)
    fun sign(seed: ByteArray, data: ByteArray) = encode(Ed25519Sign(seed).sign(data))

    fun words(entropy: ByteArray, list: List<String>): String {
        require(entropy.size == 32 && list.size == 2048)
        val bytes = entropy + digest(entropy)[0]
        return try {
            (0 until 24).joinToString(" ") { index ->
                var n = 0
                for (bit in index*11 until (index+1)*11) n = n*2 + ((bytes[bit/8].toInt() ushr (7-bit%8)) and 1)
                list[n]
            }
        } finally { bytes.fill(0) }
    }
    fun entropy(phrase: String, list: List<String>): ByteArray {
        val parts = Normalizer.normalize(phrase,Normalizer.Form.NFKD).trim().split(Regex("\\s+"))
        require(parts.size == 24 && list.size == 2048)
        val bytes = ByteArray(33)
        try {
            parts.forEachIndexed { i,word ->
                val n = list.binarySearch(word)
                require(n >= 0)
                for (j in 0..10) {
                    val bit = 11*i+j
                    bytes[bit/8] = (bytes[bit/8].toInt() or (((n ushr (10-j)) and 1) shl (7-bit%8))).toByte()
                }
            }
            val raw = bytes.copyOf(32)
            if (digest(raw)[0] != bytes[32]) { raw.fill(0); throw IllegalArgumentException("Invalid checksum") }
            return raw
        } finally { bytes.fill(0) }
    }

    private fun context(account: String,generation: String,role: String,epoch:Int=1) =
        tuple("comfer",1,"key-wrap",account,generation,epoch,role)
    // Old grants contain one key. Later grants append a 32-byte key per epoch.
    fun activeEpoch(keys:ByteArray):Int {
        require(keys.isNotEmpty() && keys.size % 32 == 0)
        return keys.size / 32
    }

    // Only accept a strict extension of this installation's original key history.
    fun continues(local:JSONObject, masters:ByteArray, identity:ByteArray):Boolean {
        val old = storedMasters(local)
        try {
            if (masters.size <= old.size || masters.size % 32 != 0) return false
            val stable = decode(local.getString("identity"),32)
            try {
                var diff = 0
                for (i in old.indices) diff = diff or (old[i].toInt() xor masters[i].toInt())
                return java.security.MessageDigest.isEqual(stable,identity) && diff == 0
            } finally { stable.fill(0) }
        } finally { old.fill(0) }
    }

    fun storedMasters(record:JSONObject):ByteArray {
        val epoch=record.optInt("epoch",1)
        require(epoch in 1..Int.MAX_VALUE / 32)
        return decode(record.getString("master"),epoch * 32)
    }

    private inline fun <T> withMaster(keys:ByteArray,epoch:Int,block:(ByteArray)->T):T {
        require(epoch in 1..activeEpoch(keys))
        if(keys.size==32) return block(keys)
        val key=keys.copyOfRange((epoch-1)*32,epoch*32)
        return try { block(key) } finally { key.fill(0) }
    }

    private fun wrapDataKey(keys:ByteArray,key:ByteArray,aad:ByteArray):JSONObject {
        val epoch=activeEpoch(keys)
        return withMaster(keys,epoch) { seal(it,key,aad,epoch) }
    }

    private fun openDataKey(keys:ByteArray,box:JSONObject,aad:ByteArray):ByteArray {
        val epoch=box.get("keyEpoch") as Int
        return withMaster(keys,epoch) { open(it,box,aad,epoch) }
    }

    private fun seal(key: ByteArray, raw: ByteArray, aad: ByteArray, epoch:Int=1): JSONObject {
        val encrypted = XChaCha20Poly1305(key).encrypt(raw,aad)
        return JSONObject().put("version",1).put("keyEpoch",epoch).put("algorithm","xchacha20poly1305-ietf")
            .put("nonce",encode(encrypted.copyOfRange(0,24))).put("ciphertext",encode(encrypted.copyOfRange(24,encrypted.size)))
    }
    fun newNoteMember(scope: EnrollmentScope, note: com.jeerovan.comfer.notes.Note, mutation: String,
                      operation: String, master: ByteArray, identity: ByteArray,
                      authored: com.jeerovan.comfer.notes.NoteEdit? = null, storePayload: ((ByteArray)->String)? = null): JSONObject {
        val edit = authored ?: NoteEdit.fromSavedTime(note.updatedAt, mutation)
        return noteMember(scope,note,edit,operation,0,master,identity,storePayload)
    }

    fun updatedNoteMember(scope: EnrollmentScope, note: Note, edit: NoteEdit, operation: String,
                          baseRevision: Long, master: ByteArray, identity: ByteArray, storePayload: ((ByteArray)->String)? = null): JSONObject {
        require(baseRevision > 0)
        return noteMember(scope,note,edit,operation,baseRevision,master,identity,storePayload)
    }

    fun noteIdentity(identity:ByteArray,id:String) = encode(hmac(identity, tuple("comfer", 1, "entity-id", "note", id)))

    private fun noteSchema(note: Note): Int {
        val active = when {
            note.content.hasChecklistIds -> if (note.content.images.isEmpty()) 11 else 13
            note.content.images.isNotEmpty() && note.content.marks.isNotEmpty() -> 9
            note.content.marks.isNotEmpty() -> 7
            note.content.images.isNotEmpty() -> 5
            else -> 1
        }
        return if (note.deletedAt == null) active else active + 1
    }

    private fun noteDocument(note: Note, authored: NoteEdit): JSONObject {
        val edit = JSONObject().put("utcMicros", authored.utcMicros)
            .put("id", authored.id)
        val document = JSONObject().put("version", noteSchema(note)).put("id", note.id).put("title", note.content.title)
            .put("text", note.content.text).put("createdUtcMillis", note.createdAt).put("edit", edit)
            .put("order", note.order).put("pinned", note.pinned).put("color", note.color)
        note.deletedAt?.let { document.put("deletedAt",it) }
        if (note.content.marks.isNotEmpty()) {
            val marks = org.json.JSONArray()
            for (mark in note.content.marks) {
                marks.put(JSONObject().put("start",mark.start).put("end",mark.end)
                    .put("kind",mark.kind).put("value",mark.value))
            }
            document.put("marks",marks)
        }
        return document
    }

    internal fun encodePlainNote(note: Note, authored: NoteEdit, externalAllowed: Boolean = false): ByteArray {
        val plain = noteDocument(note,authored).toString().toByteArray(Charsets.UTF_8)
        if (!externalAllowed && plain.size > 256 * 1024 - 16) {
            plain.fill(0)
            throw PlainNoteTooLarge()
        }
        return plain
    }

    private fun noteMember(scope: EnrollmentScope, note: Note, authored: NoteEdit, operation: String,
                           baseRevision: Long, master: ByteArray, identity: ByteArray, storePayload: ((ByteArray)->String)?): JSONObject {
        require(note.content.images.isEmpty() && note.hasSupportedSyncContent())
        if (note.content.marks.isNotEmpty()) note.content.validate()
        note.content.requireEditableSize()
        val wireId = noteIdentity(identity,note.id)
        val schema=noteSchema(note)
        return encryptedMember(scope,"note",wireId,operation,baseRevision,schema,encodePlainNote(note,authored,storePayload != null),master, storePayload=storePayload)
    }

    fun photoMember(scope:EnrollmentScope,note:Note,edit:NoteEdit,operation:String,base:Long,master:ByteArray,identity:ByteArray,
                    descriptors:List<JSONObject>, storePayload: ((ByteArray)->String)? = null):JSONObject {
        require(note.hasSupportedSyncContent() && descriptors.isNotEmpty() && descriptors.size == note.content.images.size)
        val schema=noteSchema(note)
        if (note.content.marks.isNotEmpty()) note.content.validate()
        note.content.requireEditableSize()
        val doc=noteDocument(note,edit)
        val end=com.jeerovan.comfer.notes.NoteFormatting.canvas(note.content).length
        doc.put("version",schema).put("photos",org.json.JSONArray(descriptors))
            .put("photoOffsets",org.json.JSONArray(note.content.images.map { it.offset ?: end }))
        val bytes=doc.toString().toByteArray(Charsets.UTF_8)
        if(storePayload==null && bytes.size>256*1024-16) { bytes.fill(0); throw PlainNoteTooLarge() }
        return encryptedMember(scope,"note",noteIdentity(identity,note.id),operation,base,schema,bytes,master,storePayload=storePayload).also { member ->
            descriptors.forEach { member.getJSONArray("objects").put(it.getString("objectId")) }
        }
    }

    fun sealPhoto(scope:EnrollmentScope,data:ByteArray,master:ByteArray):JSONObject =
        sealAttachmentPhoto(scope,data,master,"note-photo")

    fun sealJournalPhoto(scope:EnrollmentScope,data:ByteArray,master:ByteArray):JSONObject {
        require(data.size in 1..2_000_000)
        return sealAttachmentPhoto(scope,data,master,"journal-photo")
    }

    private fun sealAttachmentPhoto(scope:EnrollmentScope,data:ByteArray,master:ByteArray,purpose:String):JSONObject {
        val objectId=java.util.UUID.randomUUID().toString()
        fun aad(use:String)=tuple("comfer",1,purpose,scope.account,scope.generation,objectId,1,use)
        val key=fresh()
        try {
            val sealed=XChaCha20Poly1305(key).encrypt(data,aad("bytes"))
            val bytes=sealed.copyOfRange(24,sealed.size)
            val descriptor=JSONObject().put("objectId",objectId).put("size",bytes.size).put("sha256",hex(bytes))
                .put("nonce",encode(sealed.copyOfRange(0,24))).put("key",wrapDataKey(master,key,aad("key")))
            return JSONObject().put("descriptor",descriptor).put("bytes",encode(bytes))
        } finally { key.fill(0) }
    }

    private fun validateOrder(group: String, operation: String, baseRevision: Long) {
        require(group == "notes:pinned" || group == "notes:unpinned")
        require(baseRevision >= 0 && canonicalNoteId(operation))
    }

    private fun validateOrderMembers(members: List<String>) {
        require(members.all(::canonicalNoteId) && members.toSet().size == members.size)
    }

    fun newNoteOrderMember(scope: EnrollmentScope, group: String, members: List<String>,
                           operation: String, baseRevision: Long, master: ByteArray, edit: NoteEdit? = null): JSONObject {
        validateOrder(group,operation,baseRevision)
        validateOrderMembers(members)
        val schema = if (edit == null) 1 else 2
        val document = JSONObject().put("version",schema).put("id",group)
            .put("members",org.json.JSONArray(members))
        if (edit != null) document.put("edit",JSONObject().put("utcMicros",edit.utcMicros).put("id",edit.id))
        val plain = document.toString().toByteArray(Charsets.UTF_8)
        if (plain.size > 256 * 1024 - 16) {
            plain.fill(0)
            throw PlainNoteTooLarge()
        }
        return encryptedMember(scope,"note-order",group,operation,baseRevision,schema,plain,master)
    }


    private fun parentTuple(parents: List<Pair<String,String>>) = JsonArray(parents.map { (kind,id) ->
        JsonArray(listOf(JsonPrimitive(kind),JsonPrimitive(id)))
    })

    fun taskIdentity(identity: ByteArray, kind: String, id: String) =
        encode(hmac(identity,tuple("comfer",1,"entity-id",kind,id)))

    private fun taskParents(identity: ByteArray, record: TaskDocument): List<Pair<String,String>> = buildList {
        val task = record.task
        task.parentId?.let { add("task" to taskIdentity(identity,"task",it)) }
        add("task-list" to taskIdentity(identity,"task-list",task.listId))
        add("task-order" to taskIdentity(identity,"task-order",record.groupId))
        task.seriesId?.let { add("task-series" to taskIdentity(identity,"task-series",it)) }
    }

    data class OpenedJournal(val document: JSONObject, val photo: ByteArray?)

    fun openJournalText(scope: EnrollmentScope, member: JSONObject, operation: String, base: Long,
                        master: ByteArray, identity: ByteArray, readPayload: ((JSONObject) -> ByteArray)? = null): JSONObject =
        openJournalRevision(scope, member, operation, base, master, identity, readPayload = readPayload).document

    fun openJournalRevision(scope: EnrollmentScope, member: JSONObject, operation: String, base: Long,
                            master: ByteArray, identity: ByteArray, photo: ByteArray? = null,
                            readPayload: ((JSONObject) -> ByteArray)? = null,
                            readPhoto: ((JSONObject) -> ByteArray)? = null): OpenedJournal {
        require(base >= 0 && canonicalNoteId(operation))
        require(member.get("kind") == "journal" && member.get("action") == "put")
        val wire = member.get("id") as String
        decode(wire, 32)
        val box = member.getJSONObject("envelope")
        require(box.get("version") == 1 && box.get("schemaVersion") == 1)
        val objects = member.getJSONArray("objects")
        require(objects.length() <= 2)
        val doc = openEntity(scope, "journal", wire, operation, base, 1, box, master, readPayload = readPayload)
        validateJournalText(doc)
        require(taskIdentity(identity, "journal", doc.getString("id")) == wire)
        val descriptor = doc.optJSONObject("photo")
        val refs = listOfNotNull(if (box.has("payloadObject")) box.getString("payloadObject") else null,
            descriptor?.getString("objectId"))
        require(refs.size == refs.toSet().size && objects.length() == refs.size &&
            (0 until objects.length()).map { objects.get(it) }.toSet() == refs.toSet())
        val ciphertext = photo ?: descriptor?.let { readPhoto?.invoke(it) }
        require((ciphertext != null) == (descriptor != null)) { "Expected the complete Journal revision" }
        val image = ciphertext?.let {
            require(it.size in 17..2_000_016)
            openAttachmentPhoto(scope, requireNotNull(descriptor), it, master, "journal-photo")
        }
        return OpenedJournal(doc, image)
    }

    /** The caller resolves the eligible row under the module lock and owns the
     * persisted transfer objects. A held row cannot stage a file here. Archive is a dated update. */
    fun journalMember(scope: EnrollmentScope, revision: JournalCloudRevision, mutation: String,
                      operation: String, base: Long, master: ByteArray, identity: ByteArray,
                      preparePhoto: (String) -> JSONObject, storePayload: ((ByteArray) -> String)? = null): JSONObject {
        val entry = revision.entry
        val change = revision.localChange
        require(entry.needsReview == null && canonicalNoteId(entry.id))
        require(base >= 0 && canonicalNoteId(operation) && canonicalNoteId(mutation))
        require(change == null || (change.entryId == entry.id && change.revision == entry.revision && change.mutationId == mutation))
        val edit = JSONObject().put("id",mutation)
        if (change == null) edit.put("historicalSavedAtMillis",entry.updatedAt)
        else edit.put("utcMicros",Math.multiplyExact(change.editedAtMillis,1000L))
        val doc = JSONObject().put("version",1).put("id",entry.id).put("text",entry.text)
            .put("day",entry.day).put("createdUtcMillis",entry.createdAt).put("sourceZone",entry.zone).put("edit",edit)
        entry.deletedAt?.let { doc.put("deletedAt", it) }
        validateJournalText(doc, entry.image != null)
        entry.image?.let { doc.put("photo", preparePhoto(it)) }
        return encodeJournal(scope, doc, operation, base, master, identity, storePayload)
    }

    fun journalTextMember(scope: EnrollmentScope, doc: JSONObject, operation: String, base: Long,
                          master: ByteArray, identity: ByteArray, storePayload: ((ByteArray) -> String)? = null): JSONObject {
        require(!doc.has("photo"))
        return encodeJournal(scope, doc, operation, base, master, identity, storePayload)
    }

    internal fun encodeJournal(scope: EnrollmentScope, doc: JSONObject, operation: String, base: Long,
                              master: ByteArray, identity: ByteArray, storePayload: ((ByteArray) -> String)?): JSONObject {
        require(base >= 0 && canonicalNoteId(operation))
        validateJournalText(doc)
        val wire = taskIdentity(identity, "journal", doc.getString("id"))
        val bytes = doc.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > 256 * 1024 - 16 && storePayload == null) {
            bytes.fill(0)
            throw IllegalArgumentException("Journal entry exceeds the inline record limit")
        }
        return encryptedMember(scope, "journal", wire, operation, base, 1, bytes, master, storePayload = storePayload).also { packet ->
            doc.optJSONObject("photo")?.let {
                val id = it.getString("objectId")
                require(packet.getJSONObject("envelope").optString("payloadObject") != id)
                packet.getJSONArray("objects").put(id)
            }
        }
    }

    private fun validateJournalText(doc: JSONObject, hasPhoto: Boolean = doc.has("photo")) {
        fun integer(obj: JSONObject, key: String): Long = when (val v = obj.get(key)) {
            is Int -> v.toLong()
            is Long -> v
            else -> throw IllegalArgumentException("Expected an integer Journal field")
        }
        val fields = setOf("version", "id", "day", "createdUtcMillis", "text", "edit")
        require(doc.keys().asSequence().toSet() - "sourceZone" - "photo" - "deletedAt" == fields)
        require(!doc.has("sourceZone") || (doc.get("sourceZone") as String).length in 1..255)
        require(doc.get("version") == 1 && canonicalNoteId(doc.get("id") as String))
        val text = doc.get("text") as String
        require(text.isNotBlank() || hasPhoto)
        if (doc.has("photo")) {
            val photo = doc.getJSONObject("photo")
            require(photo.keys().asSequence().toSet() == setOf("objectId","size","sha256","nonce","key"))
            require(canonicalNoteId(photo.get("objectId") as String) && integer(photo,"size") in 17..2_000_016)
            require((photo.get("sha256") as String).matches(Regex("[0-9a-f]{64}")))
            decode(photo.get("nonce") as String,24)
            photo.getJSONObject("key")
        }
        com.jeerovan.comfer.journals.checkJournalTextSize(text)
        require(integer(doc, "day") in -100000000L..100000000L)
        val maxMillis = 8640000000000000L
        require(!doc.has("deletedAt") || integer(doc,"deletedAt") in 1..maxMillis)
        require(doc.isNull("createdUtcMillis") || integer(doc, "createdUtcMillis") in -maxMillis..maxMillis)
        val edit = doc.getJSONObject("edit")
        require(edit.length() == 2 && canonicalNoteId(edit.get("id") as String))
        if (edit.has("utcMicros")) {
            require(integer(edit, "utcMicros") in -maxMillis * 1000L..maxMillis * 1000L)
        } else {
            require(integer(edit, "historicalSavedAtMillis") in -maxMillis..maxMillis)
        }
    }

    fun taskMember(scope: EnrollmentScope, record: TaskDocument, operation: String, base: Long,
                   master: ByteArray, identity: ByteArray): JSONObject {
        require(base >= 0 && canonicalNoteId(operation))
        val wire = taskIdentity(identity,"task",record.task.id)
        val bytes = record.document().toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > 256 * 1024 - 16) {
            bytes.fill(0)
            throw IllegalArgumentException("Task exceeds envelope size")
        }
        return encryptedMember(scope,"task",wire,operation,base,1,bytes,master,taskParents(identity,record))
    }

    fun taskDeletion(scope:EnrollmentScope, id:String, replacement:String, edit:NoteEdit, operation:String, base:Long,
                     master:ByteArray, identity:ByteArray, kind:String="task", listName:String?=null, destination:String?=null):JSONObject {
        require(kind=="note" || kind=="task" || kind=="journal" || kind=="task-list")
        require((kind=="task-list") == (listName != null))
        require(base>0 && canonicalNoteId(operation) && canonicalNoteId(replacement) && replacement!=id)
        val wire=taskIdentity(identity,kind,id)
        val schema = if (destination == null) 1 else 2
        val doc=JSONObject().put("version",schema).put("id",id).put("replacementId",replacement)
            .put("edit",JSONObject().put("utcMicros",edit.utcMicros).put("id",edit.id))
        if (kind == "task-list") {
            require(!listName.isNullOrBlank() && listName.length <= 200 && id.isNotBlank() && id.length <= 256)
            doc.put("name", listName)
        }
        if (destination != null) {
            require(kind=="task-list" && destination.isNotBlank() && destination.length<=256 && destination!=id && destination!=replacement)
            doc.put("destination",destination)
        }
        val sealed=encryptedMember(scope,"$kind-deletion",wire,operation,base,schema,doc.toString().toByteArray(Charsets.UTF_8),master)
        return JSONObject().put("kind",kind).put("id",wire).put("action","delete").put("parents",JSONArray())
            .put("baseRevision",base.toString()).put("deletion",sealed.getJSONObject("envelope"))
    }

    fun openTaskDeletion(scope:EnrollmentScope,member:JSONObject,operation:String,base:Long,master:ByteArray,identity:ByteArray, kind:String="task"):JSONObject {
        require(kind=="note" || kind=="task" || kind=="journal" || kind=="task-list")
        require(member.getString("kind")==kind && member.getString("action")=="delete" && !member.has("objects") && !member.has("envelope"))
        val wire=member.getString("id")
        val box=member.getJSONObject("deletion")
        val schema=box.get("schemaVersion") as Int
        require(base>0 && (schema==1 || (kind=="task-list" && schema==2)) && canonicalNoteId(operation))
        val doc=openEntity(scope,"$kind-deletion",wire,operation,base,schema,box,master)
        val id=doc.getString("id"); val replacement=doc.getString("replacementId"); val edit=doc.getJSONObject("edit")
        if (kind=="task-list") {
            val name = doc.get("name") as String
            require(name.isNotBlank() && name.length <= 200 && id.isNotBlank() && id.length <= 256)
        }
        if (schema==2) {
            val target=doc.get("destination") as String
            require(target.isNotBlank() && target.length<=256 && target!=id && target!=replacement)
        }
        require(doc.length()==(if (schema==2) 6 else if (kind=="task-list") 5 else 4) && doc.get("version")==schema && taskIdentity(identity,kind,id)==wire &&
            canonicalNoteId(replacement) && replacement!=id && edit.length()==2 &&
            (edit.get("utcMicros") is Long || edit.get("utcMicros") is Int) && edit.getLong("utcMicros")>=0 && canonicalNoteId(edit.getString("id")))
        return doc
    }

    fun openTaskMember(scope: EnrollmentScope, member: JSONObject, operation: String, base: Long,
                       master: ByteArray, identity: ByteArray): TaskDocument {
        require(base >= 0 && canonicalNoteId(operation) && member.get("kind") == "task" && member.get("action") == "put")
        val refs = member.getJSONArray("parents")
        require(refs.length() in 2..4)
        val parents = List(refs.length()) { index ->
            val ref = refs.getJSONObject(index)
            require(ref.length() == 2)
            val id = ref.get("id") as String
            decode(id,32)
            (ref.get("kind") as String) to id
        }.sortedBy { it.first }
        val wire = member.get("id") as String
        val box = member.getJSONObject("envelope")
        require(box.get("version") == 1 && box.get("schemaVersion") == 1)
        val record = TaskDocument.parse(openEntity(scope,"task",wire,operation,base,1,box,master,parents))
        require(taskIdentity(identity,"task",record.task.id) == wire && taskParents(identity,record) == parents)
        return record
    }

    fun taskCollectionMember(scope: EnrollmentScope, kind: String, doc: JSONObject, op: String, base: Long,
                             master: ByteArray, identity: ByteArray): JSONObject {
        require(base >= 0 && canonicalNoteId(op))
        val refs=taskCollectionParents(kind,doc,identity)
        val bytes=doc.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > 256*1024-16) { bytes.fill(0); throw IllegalArgumentException("Task order exceeds envelope size") }
        return encryptedMember(scope,kind,taskIdentity(identity,kind,doc.getString("id")),op,base,1,bytes,master,refs)
    }

    fun openTaskCollection(scope: EnrollmentScope, member: JSONObject, op: String, base: Long,
                           master: ByteArray, identity: ByteArray): JSONObject {
        require(base >= 0 && canonicalNoteId(op) && member.get("action") == "put")
        val kind=member.get("kind") as String
        require(kind in setOf("task-list","task-order","task-series"))
        val raw=member.getJSONArray("parents")
        require(raw.length()<=2)
        val parents=List(raw.length()) { at ->
            val ref=raw.getJSONObject(at)
            require(ref.length()==2)
            val id=ref.get("id") as String;decode(id,32)
            (ref.get("kind") as String) to id
        }.sortedBy { it.first }
        val wire=member.get("id") as String
        val box=member.getJSONObject("envelope")
        require(box.get("version")==1 && box.get("schemaVersion")==1)
        val doc=openEntity(scope,kind,wire,op,base,1,box,master,parents)
        require(taskCollectionParents(kind,doc,identity)==parents && taskIdentity(identity,kind,doc.getString("id"))==wire)
        return doc
    }

    fun sealLayout(scope: EnrollmentScope, op: String, home: LauncherLayout, master: ByteArray): JSONObject {
        require(canonicalNoteId(op))
        val plain = home.encode().toByteArray()
        try {
            require(plain.size <= 256 * 1024 - 16)
            return encryptedMember(scope, "launcher-layout", op, op, 0, 1, plain, master).getJSONObject("envelope")
        } finally { plain.fill(0) }
    }

    fun openLayout(scope: EnrollmentScope, op: String, box: JSONObject, master: ByteArray): LauncherLayout {
        require(canonicalNoteId(op))
        require(box.getInt("schemaVersion") == 1 && box.getInt("version") == 1)
        val doc = openEntity(scope, "launcher-layout", op, op, 0, 1, box, master)
        return kotlinx.serialization.json.Json.decodeFromString<LauncherLayout>(doc.toString())
    }

    fun sealLabels(scope:EnrollmentScope,op:String,edits:org.json.JSONArray,master:ByteArray):JSONObject {
        val plain=JSONObject().put("version",1).put("edits",edits).toString().toByteArray()
        require(plain.size<=256*1024-16)
        return encryptedMember(scope,"label",op,op,0,1,plain,master).getJSONObject("envelope")
    }

    fun openLabels(scope:EnrollmentScope,op:String,box:JSONObject,master:ByteArray):org.json.JSONArray {
        require(com.jeerovan.comfer.notes.canonicalNoteId(op))
        require(box.getInt("schemaVersion")==1 && box.getInt("version")==1)
        val doc=openEntity(scope,"label",op,op,0,1,box,master)
        require(doc.getInt("version")==1 && doc.length()==2)
        return doc.getJSONArray("edits").also { require(it.length() in 1..64) }
    }

    private fun entityContext(scope: EnrollmentScope, kind: String, id: String, operation: String,
                              baseRevision: Long, schema: Int, parents: JsonArray) =
        arrayOf("comfer",1,"entity",scope.account,scope.generation,kind,id,operation,baseRevision.toString(),
            schema,1,parents)

    private fun encryptedMember(scope: EnrollmentScope, kind: String, wireId: String, operation: String,
                                baseRevision: Long, schema: Int, plain: ByteArray, master: ByteArray,
                                parents: List<Pair<String,String>> = emptyList(), storePayload: ((ByteArray)->String)? = null): JSONObject {
        val context = entityContext(scope,kind,wireId,operation,baseRevision,schema,parentTuple(parents))
        val key = fresh()
        try {
            val wrapped = wrapDataKey(master, key, tuple(*context, "data-key"))
            val data = XChaCha20Poly1305(key).encrypt(plain, tuple(*context))
            val box = JSONObject().put("version", 1).put("schemaVersion", schema).put("keyEpoch", activeEpoch(master))
                .put("wrappedKey", wrapped).put("nonce", encode(data.copyOfRange(0, 24)))
            val ciphertext = data.copyOfRange(24, data.size)
            val objects = org.json.JSONArray()
            if ((kind == "note" || kind == "journal") && ciphertext.size > 256 * 1024) {
                val objectId = (storePayload ?: throw PlainNoteTooLarge())(ciphertext)
                require(com.jeerovan.comfer.notes.canonicalNoteId(objectId))
                objects.put(objectId)
                box.put("payloadObject", objectId).put("ciphertextSize", ciphertext.size.toString())
                    .put("ciphertextSha256", hex(ciphertext))
            } else box.put("ciphertext", encode(ciphertext))
            return JSONObject().put("kind", kind).put("id", wireId).put("action", "put")
                .put("baseRevision", baseRevision.toString()).put("parents", org.json.JSONArray(parents.map { (kind,id) -> JSONObject().put("kind",kind).put("id",id) }))
                .put("objects", objects).put("envelope", box)
        } finally { key.fill(0); plain.fill(0) }
    }

    /** Authenticates the same envelope and logical identity as the companion. */
    fun openPlainNote(scope: EnrollmentScope, wireId: String, operation: String, baseRevision: Long,
                      box: JSONObject, master: ByteArray, identity: ByteArray): Note =
        openAuthoredNote(scope,wireId,operation,baseRevision,box,master,identity).note

    data class AuthoredNote(val note: Note, val edit: NoteEdit)

    fun openAuthoredNote(scope: EnrollmentScope, wireId: String, operation: String, baseRevision: Long,
                         box: JSONObject, master: ByteArray, identity: ByteArray,
                         readPhoto: ((JSONObject)->com.jeerovan.comfer.notes.NoteImage)? = null, metadataOnly:Boolean=false, readPayload: ((JSONObject)->ByteArray)? = null): AuthoredNote =
        openNoteDocument(scope,wireId,operation,baseRevision,box,master,identity,readPhoto,metadataOnly,readPayload).authored

    internal class NoteDocument(val authored:AuthoredNote, val document:JSONObject) {
        val objects:List<String> = document.optJSONArray("photos")?.let { photos ->
            List(photos.length()) { photos.getJSONObject(it).getString("objectId") }
        }.orEmpty()
    }

    private fun openNoteDocument(scope: EnrollmentScope, wireId: String, operation: String, baseRevision: Long,
                         box: JSONObject, master: ByteArray, identity: ByteArray,
                         readPhoto: ((JSONObject)->com.jeerovan.comfer.notes.NoteImage)? = null, metadataOnly:Boolean=false, readPayload: ((JSONObject)->ByteArray)? = null): NoteDocument {
        fun uuid(value: String) = java.util.UUID.fromString(value).also {
            require(it.toString() == value && it.version() == 4 && it.variant() == 2)
        }
        fun integer(obj: JSONObject, field: String): Long = when (val value = obj.get(field)) {
            is Long -> value
            is Int -> value.toLong()
            else -> error("Unsupported note field")
        }
        uuid(operation)
        val schema=integer(box,"schemaVersion")
        val hasPhotos = schema in 3L..6L || schema in 9L..10L || schema in 13L..14L
        val positioned = schema in 5L..6L || schema in 9L..10L || schema in 13L..14L
        val formatted = schema in 7L..14L
        require(baseRevision >= 0 && box.getInt("version") == 1 && schema in 1L..14L && (!hasPhotos || readPhoto!=null || metadataOnly))
        val doc = openEntity(scope,"note",wireId,operation,baseRevision,schema.toInt(),box,master,readPayload=readPayload)
        val fields=setOf("version","id","title","text","createdUtcMillis","edit","order","pinned","color")
        val inBin=schema % 2L == 0L
        val expected=fields + (if(formatted) setOf("marks") else emptySet()) + (if(positioned) setOf("photoOffsets") else emptySet()) + (if(inBin) setOf("deletedAt") else emptySet()) + (if(hasPhotos) setOf("photos") else emptySet())
        require(doc.keys().asSequence().toSet()==expected)
        require(integer(doc,"version") == schema)
        val deletedAt=if (inBin) integer(doc,"deletedAt").also { require(it in 0L..8640000000000000L) } else null
        val id = doc.get("id") as String
        uuid(id)
        require(encode(hmac(identity, tuple("comfer",1,"entity-id","note",id))) == wireId)
        val edit = doc.getJSONObject("edit")
        uuid(edit.get("id") as String)
        val micros = integer(edit,"utcMicros")
        require(micros >= 0)
        val title=doc.get("title") as String
        val text=doc.get("text") as String
        val images=if (!hasPhotos || metadataOnly) emptyList() else {
            val photos=doc.getJSONArray("photos")
            require(photos.length()>0)
            val offsets=if(positioned) doc.getJSONArray("photoOffsets") else null
            require(offsets==null || offsets.length()==photos.length())
            val ids=mutableSetOf<String>()
            List(photos.length()) { index ->
                val descriptor=photos.getJSONObject(index)
                require(ids.add(descriptor.getString("objectId")))
                val offset=offsets?.let { it.get(index) as? Int ?: error("Invalid photo offset") }
                requireNotNull(readPhoto)(descriptor).copy(offset=offset)
            }
        }
        val marks = if (!formatted) emptyList() else {
            val runs = doc.getJSONArray("marks")
            require(runs.length() > 0)
            val end = title.length.toLong() + if (text.isEmpty()) 0L else 1L + text.length
            List(runs.length()) { i ->
                val m = runs.getJSONObject(i)
                require(m.keys().asSequence().toSet() == setOf("start","end","kind","value"))
                val start = integer(m,"start")
                val stop = integer(m,"end")
                require(start >= 0 && start < stop && stop <= end && stop <= Int.MAX_VALUE)
                com.jeerovan.comfer.notes.NoteMark(start.toInt(),stop.toInt(),m.get("kind") as String,m.get("value") as String)
            }
        }
        val content=com.jeerovan.comfer.notes.NoteContent(title=title,text=text,images=images,marks=marks)
        content.validate()
        require(content.hasChecklistIds == (schema >= 11L))
        if (box.has("payloadObject") || formatted) content.requireEditableSize()
        val note = Note(id=id,
            content=content,
            createdAt=integer(doc,"createdUtcMillis"), updatedAt=micros / 1000,
            order=integer(doc,"order"), deletedAt=deletedAt, pinned=doc.get("pinned") as Boolean, color=doc.get("color") as String)
        return NoteDocument(AuthoredNote(note, NoteEdit(micros,edit.getString("id"))),doc)
    }

    /** The sync envelope contains all the data needed to compare and resend a photo edit.
     * Photo bytes stay in their existing immutable objects. */
    fun openProtectedRevision(scope:EnrollmentScope, wire:String, member:JSONObject, operation:String, base:Long,
                              master:ByteArray, identity:ByteArray, readPayload:((JSONObject)->ByteArray)?=null):NoteDocument? {
        if(member.getString("id")!=wire || member.getString("kind")!="note" || member.optString("action")!="put") return null
        val box=member.getJSONObject("envelope")
        val schema=box.getInt("schemaVersion")
        if(schema !in setOf(1,3,5,7,9,11,13)) return null
        val payload = if(box.has("payloadObject")) box.getString("payloadObject") else null
        if(payload != null && readPayload == null) return null
        val version=openNoteDocument(scope,wire,operation,base,box,master,identity,metadataOnly=true,readPayload=readPayload)
        val ids=version.objects
        val refs = ids + listOfNotNull(payload)
        val pins = member.optJSONArray("objects")
        if(refs.isNotEmpty() && pins==null) return null
        if(pins!=null) require(pins.length()==refs.size && List(pins.length(),pins::getString).toSet()==refs.toSet() &&
            refs.distinct().size==refs.size)
        if(schema in setOf(3,5,9,13)) {
            require(ids.isNotEmpty() && ids.all(::canonicalNoteId) && ids.distinct().size==ids.size)
            if(schema!=3) {
                val offsets=version.document.getJSONArray("photoOffsets")
                require(offsets.length()==ids.size)
                val end=com.jeerovan.comfer.notes.NoteFormatting.canvas(version.authored.note.content).length
                val positions=List(offsets.length()) { offsets.get(it) as Int }
                require(positions.all { it in 0..end } && positions.zipWithNext().all { it.first<=it.second })
            }
        } else require(ids.isEmpty())
        return version
    }

    fun rebaseProtectedRevision(scope:EnrollmentScope, wire:String, version:NoteDocument, operation:String,
                                base:Long, master:ByteArray, replacementId:String?=null, storePayload:((ByteArray)->String)?=null):JSONObject {
        val doc=if(replacementId==null) version.document else {
            require(base==0L && canonicalNoteId(replacementId))
            JSONObject(version.document.toString()).put("id",replacementId)
        }
        val member=encryptedMember(scope,"note",wire,operation,base,doc.getInt("version"),doc.toString().toByteArray(Charsets.UTF_8),master,storePayload=storePayload)
        version.objects.forEach { member.getJSONArray("objects").put(it) }
        return member
    }

    fun openPhoto(scope:EnrollmentScope, descriptor:JSONObject, ciphertext:ByteArray, master:ByteArray):ByteArray =
        openAttachmentPhoto(scope,descriptor,ciphertext,master,"note-photo")

    private fun openAttachmentPhoto(scope:EnrollmentScope, descriptor:JSONObject, ciphertext:ByteArray,
                                    master:ByteArray, purpose:String):ByteArray {
        val objectId=descriptor.getString("objectId")
        require(ciphertext.size==descriptor.getInt("size") && hex(ciphertext)==descriptor.getString("sha256"))
        fun context(use:String)=tuple("comfer",1,purpose,scope.account,scope.generation,objectId,1,use)
        val key=openDataKey(master,descriptor.getJSONObject("key"),context("key"))
        return try {
            XChaCha20Poly1305(key).decrypt(decode(descriptor.getString("nonce"),24)+ciphertext,context("bytes"))
        } finally { key.fill(0) }
    }

    fun openNoteOrder(scope: EnrollmentScope, group: String, operation: String, baseRevision: Long,
                      box: JSONObject, master: ByteArray): List<String> = openNoteOrderDocument(scope,group,operation,baseRevision,box,master).members

    fun openNoteOrderDocument(scope: EnrollmentScope, group: String, operation: String, baseRevision: Long,
                              box:JSONObject,master:ByteArray):com.jeerovan.comfer.notes.NoteGroupOrder {
        validateOrder(group,operation,baseRevision)
        val schema=box.get("schemaVersion")
        require(box.get("version")==1 && (schema==1 || schema==2))
        val doc=openEntity(scope,"note-order",group,operation,baseRevision,schema as Int,box,master)
        require(doc.get("version")==schema && doc.get("id")==group)
        val stamp=if (schema==2) {
            val edit=doc.getJSONObject("edit")
            val time=edit.get("utcMicros")
            require(doc.length()==4 && edit.length()==2 && (time is Int || time is Long))
            NoteEdit((time as Number).toLong(),edit.get("id") as String)
        } else { require(doc.length()==3); null }
        val ids = doc.getJSONArray("members")
        return com.jeerovan.comfer.notes.NoteGroupOrder(List(ids.length()) { ids.get(it) as String }.also(::validateOrderMembers),stamp)
    }

    private fun openEntity(scope: EnrollmentScope, kind: String, wireId: String, operation: String,
                           baseRevision: Long, schema: Int, box: JSONObject, master: ByteArray,
                           parents: List<Pair<String,String>> = emptyList(), readPayload: ((JSONObject)->ByteArray)? = null): JSONObject {
        val context = entityContext(scope,kind,wireId,operation,baseRevision,schema,parentTuple(parents))
        val wrapped = box.getJSONObject("wrappedKey")
        require(box.get("keyEpoch") == wrapped.get("keyEpoch"))
        val key = openDataKey(master, wrapped, tuple(*context, "data-key"))
        try {
            val encrypted = if (box.has("payloadObject")) {
                require((kind == "note" || kind == "journal") && !box.has("ciphertext"))
                require(com.jeerovan.comfer.notes.canonicalNoteId(box.getString("payloadObject")))
                val size = box.getString("ciphertextSize").toInt()
                require((kind != "journal" || size > 256 * 1024) && size in 16..64*1024*1024 && size.toString()==box.getString("ciphertextSize"))
                val hash = box.getString("ciphertextSha256")
                require(hash.matches(Regex("[0-9a-f]{64}")))
                requireNotNull(readPayload)(box).also { require(it.size == size && hex(it) == hash) }
            } else {
                val encoded = box.getString("ciphertext")
                require(encoded.length <= 349548)
                val maximum = 256 * 1024 + if (kind == "note") 16 else 0
                base64.decode(encoded).also { require(it.size in 16..maximum && encode(it) == encoded) }
            }
            val bytes = XChaCha20Poly1305(key).decrypt(decode(box.getString("nonce"),24) + encrypted, tuple(*context))
            try {
                return JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            } finally { bytes.fill(0) }
        } finally { key.fill(0) }
    }

    private fun open(key: ByteArray, box: JSONObject,aad: ByteArray,epoch:Int=1): ByteArray {
        require(box.get("keyEpoch")==epoch)
        require(box.length()==5 && box.getInt("version")==1 && box.getString("algorithm")=="xchacha20poly1305-ietf")
        return XChaCha20Poly1305(key).decrypt(decode(box.getString("nonce"),24) + decode(box.getString("ciphertext"),48),aad)
    }
    fun root(account: String,generation: String,owner: String,wrap: ByteArray): JSONObject {
        val master = fresh()
        try {
            val identity = derive(master,account,"logical-identity")
            return try {
                JSONObject().put("ownershipPublicKey",owner)
                    .put("masterEnvelope",seal(wrap,master,context(account,generation,"master")))
                    .put("identityEnvelope",seal(master,identity,context(account,generation,"logical-identity")))
            } finally { identity.fill(0) }
        } finally { master.fill(0) }
    }
    fun rotateRoot(account:String,generation:String,owner:String,wrap:ByteArray,
                   previous:ByteArray,identity:ByteArray):JSONObject {
        val epoch=activeEpoch(previous)+1
        val active=fresh()
        return try {
            val history=JSONArray()
            for (n in 1 until epoch) withMaster(previous,n) {
                history.put(seal(wrap,it,context(account,generation,"master",n),n))
            }
            JSONObject().put("ownershipPublicKey",owner)
                .put("masterEnvelope",seal(wrap,active,context(account,generation,"master",epoch),epoch))
                .put("identityEnvelope",seal(active,identity,context(account,generation,"logical-identity",epoch),epoch))
                .put("previousMasterEnvelopes",history)
        } finally { active.fill(0) }
    }

    fun unlock(account: String,generation: String,root: JSONObject,wrap: ByteArray): Pair<ByteArray,ByteArray> {
        val history=if (root.has("previousMasterEnvelopes")) root.getJSONArray("previousMasterEnvelopes") else JSONArray()
        val epoch=history.length()+1
        val masters=ByteArray(epoch*32)
        try {
            for(n in 1..epoch) {
                val box=if(n==epoch) root.getJSONObject("masterEnvelope") else history.getJSONObject(n-1)
                val key=open(wrap,box,context(account,generation,"master",n),n)
                try { key.copyInto(masters,(n-1)*32) } finally { key.fill(0) }
            }
            return masters to withMaster(masters,epoch) {
                open(it,root.getJSONObject("identityEnvelope"),context(account,generation,"logical-identity",epoch),epoch)
            }
        } catch(e:Exception) { masters.fill(0);throw e }
    }
}
