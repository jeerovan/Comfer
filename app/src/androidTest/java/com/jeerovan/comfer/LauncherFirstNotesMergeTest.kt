package com.jeerovan.comfer

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.jeerovan.comfer.notes.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.util.UUID

class LauncherFirstNotesMergeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun linkedAccountAutomaticallyMergesAndReplaysLostReply() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        org.junit.Assume.assumeTrue((android.os.Build.HARDWARE in setOf("ranchu","goldfish") ||
            instrumentation.targetContext.packageName == "com.jeerovan.comfer.feedqa") &&
            InstrumentationRegistry.getArguments().getString("isolatedNotes") == "1")
        val context=instrumentation.targetContext
        val db=NotesDatabase.get(context)
        val store=NotesStore(db)
        val local=runBlocking {
            store.initialize()
            check(store.snapshot().notes.isEmpty())
            val saved=store.commit(store.newDraft(NoteContent(title="Weekend",text="From launcher")))
            store.finishDraft(saved)
            saved.note
        }
        fun uuid()=UUID.randomUUID().toString()
        val account=uuid()
        val generation=uuid()
        val owner=uuid()
        var root:JSONObject?=null
        var device=""
        val transport=mutableMapOf<String,JSONObject>()
        val sends=mutableListOf<String>()
        val accepted=mutableMapOf<String,JSONObject>()
        val start=uuid()
        val end=uuid()
        val watermark=uuid()
        val lateCursor=uuid()
        var later:JSONObject?=null
        var loseDeleteReply=true
        var allDevicesReady=true
        var holdLegacyUploads=false
        var denyFeed=false
        var expireFeed=false
        var peerEdit:JSONObject?=null
        val editedCursor=uuid()
        var stateReads=0
        val cursors=mutableListOf<String>()
        val c=EnrollmentCrypto
        val session=object:BillingRecordStore {
            var data=JSONObject().put("owner",owner).put("credential","fixture")
            override fun read()=JSONObject(data.toString())
            override fun write(value:JSONObject) { data=value }
            override fun clear() { data=JSONObject() }
        }
        val http:BillingHttp={url,body,bearer,headers ->
            val response=JSONObject().put("version",1)
            if (url.contains("/sync/")) {
                check(bearer!=null && headers["x-comfer-device"]==device)
                response.put("generation",generation)
            }
            when {
                url.endsWith("/get-session") -> response.put("user",JSONObject().put("id",owner).put("emailVerified",true))
                    .put("session",JSONObject().put("userId",owner).put("expiresAt",Instant.now().plusSeconds(300).toString()))
                url.endsWith("/token") -> {
                    val claims=JSONObject().put("sub",owner).put("exp",Instant.now().epochSecond+300)
                    response.put("token","fixture."+c.encode(claims.toString().toByteArray())+".fixture")
                }
                url.endsWith("/prepare") -> response.put("accountId",account).put("generation",generation).put("root",root?:JSONObject.NULL)
                url.endsWith("/root") -> {
                    root=body!!.getJSONObject("root")
                    device=body.getJSONObject("device").getString("id")
                    response.put("accountId",account).put("generation",generation).put("deviceId",device)
                }
                url.endsWith("/membership") -> response.put("accountId",account).put("generation",generation)
                    .put("deviceId",device).put("status","active").put("ownerProof",true)
                url.contains("/bootstrap/") -> {
                    response.put("bootstrapId",body!!.getString("bootstrapId"))
                    when(url.substringAfterLast('/')) {
                        "start" -> response.put("cursor",start)
                        "page" -> response.put("entries",JSONArray(transport.values.toList())).put("nextCursor",end).put("complete",true)
                        "complete" -> response.put("cursor",watermark)
                        else -> error("Unexpected bootstrap route")
                    }
                }
                url.endsWith("/feed") -> {
                    val cursor=body!!.getString("cursor")
                    cursors.add(cursor)
                    if (denyFeed) throw BillingResponse(403,"access_denied")
                    if (expireFeed) {
                        expireFeed=false
                        throw BillingResponse(409,"bootstrap_required")
                    }
                    val groups=JSONArray()
                    val next=if (later!=null && cursor==watermark) {
                        val entry=requireNotNull(later)
                        groups.put(JSONObject().put("operationId",entry.getString("operationId"))
                            .put("members",JSONArray().put(entry)))
                        lateCursor
                    } else if (peerEdit!=null && cursor==lateCursor) {
                        val entry=requireNotNull(peerEdit)
                        groups.put(JSONObject().put("operationId",entry.getString("operationId"))
                            .put("members",JSONArray().put(entry)))
                        editedCursor
                    } else cursor
                    assertEquals(2,body.getInt("noteSchemaVersion"))
                    response.put("cursor",next).put("groups",groups).put("hasMore",false).put("binSyncReady",allDevicesReady)
                }
                url.endsWith("/operations") -> {
                    sends+=body!!.toString()
                    if (holdLegacyUploads) throw BillingResponse(426,"note_order_upgrade_required")
                    val operation=body.getString("operationId")
                    val member=body.getJSONArray("members").getJSONObject(0)
                    val id=member.getString("id")
                    val old=transport[id]
                    if (old!=null && old.getString("operationId")!=operation &&
                        old.getString("revision")!=member.getString("baseRevision")) throw BillingResponse(409,"stale_revision")
                    val revision=(member.getString("baseRevision").toLong()+1).toString()
                    transport[id]=JSONObject(member.toString()).put("operationId",operation).put("revision",revision)
                    accepted[operation]=JSONObject().put("kind","note").put("id",id).put("revision",revision)
                    if (member.getString("action")=="delete" && loseDeleteReply) {
                        loseDeleteReply=false
                        throw IOException("Synthetic lost purge reply")
                    }
                    if(sends.size==1) throw IOException("Synthetic lost acknowledgement")
                    response.put("operationId",operation).put("members",JSONArray().put(JSONObject()
                        .put("kind","note").put("id",id).put("revision",revision)))
                }
                url.endsWith("/receipts") -> {
                    val ids=body!!.getJSONArray("operationIds")
                    val receipts=JSONArray()
                    for (i in 0 until ids.length()) {
                        val op=ids.getString(i)
                        accepted[op]?.let { receipts.put(JSONObject().put("operationId",op).put("members",JSONArray().put(it))) }
                    }
                    response.put("receipts",receipts)
                }
                url.endsWith("/state") -> {
                    stateReads++
                    val ids=body!!.getJSONArray("identities")
                    response.put("entities",JSONArray((0 until ids.length()).map { val ident=ids.getJSONObject(it)
                        transport[ident.getString("id")] ?: JSONObject(ident.toString()).put("revision","0").put("state","missing") }))
                }
                else -> error("Unexpected transport route: "+url.substringAfterLast('/'))
            }
        }
        fun reopen()=LauncherEnrollment(context,PlayBillingAccount(session,http))
        val enrollment=reopen()
        val scope=runBlocking {
            val s=enrollment.prepare().first
            val words=enrollment.newWords(s)
            enrollment.acknowledge(s,words)
            enrollment.registerReviewed(s)
            s
        }
        val issuer="https://auth.jeero.one/v1/projects/comfer/environments/production/auth"
        val slot="comfer.enrollment.v1."+c.hex(c.tuple(PlayBillingAccount.serviceOrigin,issuer,owner,account,generation))
        val grant=requireNotNull(BillingSessionFile(context,slot,slot).read())
        val peer=local.copy(content=NoteContent(title="Weekend",text="From cloud"),order=4)
        val op=uuid()
        val member=c.newNoteMember(scope,peer,uuid(),op,c.decode(grant.getString("master"),32),c.decode(grant.getString("identity"),32))
        transport[member.getString("id")]=member.put("operationId",op).put("revision","1")
        compose.setContent { LauncherEnrollmentForm(enrollment) {} }
        fun awaitLabel(res:Int):SemanticsNodeInteraction {
            val label=context.getString(res)
            compose.waitUntil(20000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            return compose.onNodeWithText(label)
        }
        awaitLabel(R.string.notes_merge_verified)
        compose.onNodeWithText("Keep both").assertDoesNotExist()
        compose.onNodeWithText("Review Notes merge").assertDoesNotExist()
        runBlocking {
            val notes=store.snapshot().notes.sortedBy { it.order }
            assertEquals(listOf("From cloud","From launcher"),notes.map { it.content.text })
            assertEquals(local.id,notes.first().id)
            assertNotEquals(local.id,notes.last().id)
            assertNull(store.dao.mergeState(slot)?.safety)
        }
        assertEquals(2,sends.size)
        assertEquals(sends.first(),sends.last())
        assertEquals(2,transport.size)
        // Another device creates a note only after the first merge was verified.
        val late=local.copy(id=uuid(),content=NoteContent(title="Weekend",text="After first sync"),order=12)
        val operation=uuid()
        val update=c.newNoteMember(scope,late,uuid(),operation,c.decode(grant.getString("master"),32),
            c.decode(grant.getString("identity"),32)).put("operationId",operation).put("revision","1")
        later=update
        transport[update.getString("id")]=update
        runBlocking {
            reopen().syncEnrolledNotes(store)
            assertEquals("After first sync",store.note(late.id)?.content?.text)
            reopen().syncEnrolledNotes(store)
            assertEquals(lateCursor,cursors.last())
            assertEquals(3,store.snapshot().notes.size)
            assertEquals(1L,store.dao.syncHead(slot,late.id)?.cloudRevision)
            assertEquals(2,sends.size)

            // Purge while disconnected. A new coordinator must publish it once.
            val binned=store.mutate(late.id,requireNotNull(store.note(late.id)).revision) {
                it.copy(deletedAt=System.currentTimeMillis())
            }
            store.purge(binned)
            assertNull(store.note(late.id))
            try {
                reopen().syncEnrolledNotes(store)
                fail("A lost purge reply must leave the operation retryable")
            } catch (_:IOException) {}
            reopen().syncEnrolledNotes(store)
            assertEquals("delete",transport.getValue(update.getString("id")).getString("action"))
            reopen().syncEnrolledNotes(store)
            assertNull(store.note(late.id))
            assertEquals(4,sends.size)
            assertEquals(sends[2],sends[3])

            val known=requireNotNull(store.note(local.id))
            val draft=store.beginEdit(known)
            store.saveDraft(draft.copy(note=known.copy(content=NoteContent(text="Offline draft"))))
            val peerWire=member.getString("id")
            val deletionOp=uuid()
            val replacement=uuid()
            transport[peerWire]=c.taskDeletion(scope,known.id,replacement,NoteEdit(1,uuid()),deletionOp,1L,
                c.decode(grant.getString("master"),32),c.decode(grant.getString("identity"),32),"note")
                .put("revision","2").put("operationId",deletionOp)
            repeat(2) {
                reopen().syncEnrolledNotes(store)
                assertNull(store.note(local.id))
                assertEquals("Offline draft",store.note(replacement)?.content?.text)
                assertTrue(store.drafts().none { it.note.content.text=="Offline draft" })
                assertEquals(1L,store.dao.syncHead(slot,replacement)?.cloudRevision)
                assertEquals(5,sends.size)
            }

            val openEditor=store.commit(store.newDraft(NoteContent(text="Independent"),creationScope=slot),creationScope=slot)
            val overlap=openEditor.note.id
            val winnerOp=uuid()
            val winner=c.newNoteMember(scope,openEditor.note.copy(content=NoteContent(text="Peer note")),uuid(),winnerOp,
                c.decode(grant.getString("master"),32),c.decode(grant.getString("identity"),32))
                .put("operationId",winnerOp).put("revision","1")
            transport[winner.getString("id")]=winner
            reopen().syncEnrolledNotes(store)
            assertEquals("Peer note",store.note(overlap)?.content?.text)
            val moved=store.drafts().single { it.id==openEditor.id }
            assertNotEquals(overlap,moved.note.id)
            assertEquals(1L,store.dao.syncHead(slot,moved.note.id)?.cloudRevision)
            val continued=store.saveDraft(openEditor.copy(note=openEditor.note.copy(content=NoteContent(text="Still typing"))))
            store.finishDraft(store.commit(continued))
            reopen().syncEnrolledNotes(store)
            assertEquals("Still typing",store.note(moved.note.id)?.content?.text)
            assertEquals("Peer note",store.note(overlap)?.content?.text)
            val sent=sends.size
            val foreground=reopen()
            foreground.syncEnrolledNotes(store)
            val readsBefore=stateReads
            val feedBefore=cursors.size
            foreground.syncEnrolledNotes(store)
            assertEquals("An idle pass still verifies the signed feed",feedBefore+1,cursors.size)
            assertEquals("An idle pass must not reread confirmed heads",readsBefore,stateReads)
            assertEquals(sent,sends.size)

            // A warm local edit still reaches the Worker even when the feed is unchanged.
            val committed=requireNotNull(store.note(moved.note.id))
            val editing=store.beginEdit(committed)
            val saved=store.saveDraft(editing.copy(note=committed.copy(content=NoteContent(text="Warm edit"))))
            store.finishDraft(store.commit(saved))
            foreground.syncEnrolledNotes(store)
            assertEquals(sent+1,sends.size)
            assertTrue(stateReads>readsBefore)
            val editedHead=requireNotNull(store.dao.syncHead(slot,moved.note.id))
            assertNull(editedHead.pendingUpload)
            assertEquals(3L,editedHead.cloudRevision)

            val remote=requireNotNull(store.note(overlap)).copy(content=NoteContent(text="Later from peer"))
            val remoteOp=uuid()
            val updateFromPeer=c.updatedNoteMember(scope,remote,NoteEdit.now(),remoteOp,1L,
                c.decode(grant.getString("master"),32),c.decode(grant.getString("identity"),32))
                .put("operationId",remoteOp).put("revision","2")
            transport[updateFromPeer.getString("id")]=updateFromPeer
            peerEdit=updateFromPeer
            foreground.syncEnrolledNotes(store)
            assertEquals("Later from peer",store.note(overlap)?.content?.text)
            assertEquals(editedCursor,store.dao.mergeState(slot)?.discoveryCursor)
            assertEquals(sent+1,sends.size)

            // Warm up the new cursor. A later denial must still stop the pass.
            foreground.syncEnrolledNotes(store)
            val beforeDenial=stateReads
            denyFeed=true
            try {
                foreground.syncEnrolledNotes(store)
                fail("Subscription denial must surface on idle sync")
            } catch (e:BillingResponse) { assertEquals(403,e.status) }
            denyFeed=false
            assertEquals(beforeDenial,stateReads)
            assertEquals("Warm edit",store.note(moved.note.id)?.content?.text)
            foreground.syncEnrolledNotes(store)
            expireFeed=true
            val beforeExpiry=cursors.size
            foreground.syncEnrolledNotes(store)
            assertFalse(expireFeed)
            assertEquals("Expired feed is requested once before bootstrap",1,
                cursors.drop(beforeExpiry).count { it==editedCursor })
            assertEquals("Later from peer",store.note(overlap)?.content?.text)
            assertEquals(sent+1,sends.size)

            val original=requireNotNull(store.note(moved.note.id))
            val at=System.currentTimeMillis()
            val inBin=store.mutate(original.id,original.revision) { it.copy(deletedAt=at) }
            allDevicesReady=false
            val beforeBin=sends.size
            foreground.syncEnrolledNotes(store)
            assertEquals("Waiting for an older device keeps the mutation local",beforeBin,sends.size)
            assertEquals(at,store.note(original.id)?.deletedAt)
            allDevicesReady=true
            foreground.syncEnrolledNotes(store)
            val binnedHead=requireNotNull(store.dao.syncHead(slot,original.id))
            val wire=c.noteIdentity(c.decode(grant.getString("identity"),32),original.id)
            val encrypted=transport.getValue(wire)
            assertEquals(2,encrypted.getJSONObject("envelope").getInt("schemaVersion"))
            assertEquals(at,store.note(original.id)?.deletedAt)
            val week=7L*24*60*60*1000
            store.cleanup(at+week-1)
            assertTrue(store.dao.purges(slot).isEmpty())
            store.cleanup(at+week)
            assertEquals(at,store.dao.purges(slot).single().expiredBinTime)
            assertNotNull("The row must survive until expiry is acknowledged",store.note(original.id))

            // The peer restored this note after the last pull. A stale conditional
            // delete may be sent once, but must never retry against the newer base.
            val restore=uuid()
            val restored=c.updatedNoteMember(scope,inBin.copy(deletedAt=null),NoteEdit.now(),restore,binnedHead.cloudRevision,
                c.decode(grant.getString("master"),32),c.decode(grant.getString("identity"),32))
                .put("operationId",restore).put("revision",(binnedHead.cloudRevision+1).toString())
            transport[wire]=restored
            expireFeed=true
            foreground.syncEnrolledNotes(store)
            assertTrue(store.dao.purges(slot).isEmpty())
            val back=requireNotNull(store.note(original.id))
            assertNull(back.deletedAt)
            assertEquals("Warm edit",back.content.text)
            assertEquals(restore,transport.getValue(wire).getString("operationId"))
            val second=System.currentTimeMillis()
            store.mutate(back.id,back.revision) { it.copy(deletedAt=second) }
            foreground.syncEnrolledNotes(store)
            store.cleanup(second+week)
            foreground.syncEnrolledNotes(store)
            assertNull(store.note(back.id))
            assertTrue(store.dao.purges(slot).isEmpty())
            assertEquals("delete",transport.getValue(wire).getString("action"))

            // An old writer must still receive other notes while its queued creation is held.
            val localOnly=store.commit(store.newDraft(NoteContent(text="Held local note"),creationScope=slot),creationScope=slot)
            store.finishDraft(localOnly)
            val cloudPeer=requireNotNull(store.note(overlap))
            val peerOperation=uuid()
            val remoteWire=c.noteIdentity(c.decode(grant.getString("identity"),32),overlap)
            val base=transport.getValue(remoteWire).getString("revision").toLong()
            transport[remoteWire]=c.updatedNoteMember(scope,cloudPeer.copy(content=NoteContent(text="Read during hold")),
                NoteEdit.now(),peerOperation,base,c.decode(grant.getString("master"),32),c.decode(grant.getString("identity"),32))
                .put("operationId",peerOperation).put("revision",(base+1).toString())
            holdLegacyUploads=true
            repeat(2) {
                try {
                    reopen().syncEnrolledNotes(store)
                    fail("Held uploads require an update")
                } catch (e:BillingResponse) { assertTrue(e.requiresNotesUpgrade) }
                assertEquals("Read during hold",store.note(overlap)?.content?.text)
                assertEquals("Held local note",store.note(localOnly.note.id)?.content?.text)
                assertTrue(localOnly.note.id in store.dao.newPublications(slot))
                assertNull("A definitive refusal must release only the obsolete frozen bytes",
                    requireNotNull(store.dao.syncHead(slot,localOnly.note.id)).pendingUpload)
            }
        }

    }
}
