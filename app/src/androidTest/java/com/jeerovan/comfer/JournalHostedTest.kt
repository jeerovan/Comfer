package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Base64
import com.jeerovan.comfer.journals.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.util.UUID

class JournalHostedTest {
    @Test fun maximumSizeJournalReadback() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("largeJournalStage")
        org.junit.Assume.assumeTrue(stage in setOf("probe", "read", "edit"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && context.packageName == "com.jeerovan.comfer.journalqa")
        val account = PlayBillingAccount(context)
        check(account.origin == "https://comfer-beta.tojeevansingh.workers.dev")
        val (scope, step) = LauncherEnrollment(context, account).prepare()
        check(scope.covered && step == EnrollmentStep.Linked && scope.account == args.getString("qaAccount"))
        if (stage == "probe") return@runBlocking
        val id = requireNotNull(args.getString("journalId"))
        val marker = requireNotNull(args.getString("marker"))
        check(marker.matches(Regex("Journal QA 8 MiB [a-f0-9]{12}")))
        val store = JournalStore(JournalDatabase.get(context))
        if (stage == "edit") {
            check(store.db.rawDao().links(id).single().cloudRevision == 1L)
            val inst = InstrumentationRegistry.getInstrumentation()
            inst.startActivitySync(Intent(context, JournalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ui = inst.uiAutomation
            fun awaitNode(match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
                fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                    if (match(node)) return node
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        find(child)?.let { return it }
                    }
                    return null
                }
                val deadline = SystemClock.elapsedRealtime() + 45000L
                while (SystemClock.elapsedRealtime() < deadline) {
                    ui.rootInActiveWindow?.let { find(it) }?.let { return it }
                    SystemClock.sleep(150)
                }
                error("Synthetic Journal control did not appear")
            }
            fun click(node: AccessibilityNodeInfo) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                check(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            }
            click(awaitNode { it.text?.startsWith(marker) == true })
            val field = awaitNode { it.isEditable && it.text?.startsWith(marker) == true }
            check(field.performAction(AccessibilityNodeInfo.ACTION_FOCUS) || field.isFocused)
            fun key(code: Int, modifiers: Int = 0) {
                val time = SystemClock.uptimeMillis()
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    check(ui.injectInputEvent(KeyEvent(time, SystemClock.uptimeMillis(), action, code, 0, modifiers), true))
                }
            }
            key(KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_CTRL_ON)
            val tail = awaitNode { it.isEditable && it.text?.endsWith("M") == true }
            val end = tail.text.length
            val selectLast = android.os.Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, end - 1)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
            }
            check(tail.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectLast))
            awaitNode { it.isEditable && it.textSelectionStart == end - 1 && it.textSelectionEnd == end }
            inst.sendStringSync("R")
            awaitNode { it.isEditable && it.text?.endsWith("R") == true }
            click(awaitNode { it.contentDescription == context.getString(R.string.journal_save) })
            // A physical device may need multiple foreground retries for a multipart upload.
            val deadline = SystemClock.elapsedRealtime() + 8 * 60_000L
            while (store.db.rawDao().links(id).single().cloudRevision != 2L) {
                check(SystemClock.elapsedRealtime() < deadline) { "Confirmed maximum Journal edit did not synchronize" }
                kotlinx.coroutines.delay(500)
            }
        }
        val entry = requireNotNull(store.cloudRevision(id)).entry
        check(entry.text.startsWith(marker))
        val bytes = entry.text.toByteArray(Charsets.UTF_8)
        check(bytes.size == 8 * 1024 * 1024)
        check(EnrollmentCrypto.hex(bytes) == args.getString("sha256"))
        val link = store.db.rawDao().links(id).single()
        check(link.cloudRevision == args.getString("revision")!!.toLong() && link.localRevision == entry.revision)
    }

    @Test fun archiveAndRestorePreserveTheAuthoredDay() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        org.junit.Assume.assumeTrue(context.packageName=="com.jeerovan.comfer.journalqa" && BuildConfig.DEBUG)
        val c = EnrollmentCrypto
        val scope = EnrollmentScope("fixture","fixture","generation",null)
        val key = ByteArray(32)
        val path = File(context.cacheDir,"qa-archive-${UUID.randomUUID()}.db")
        val db = JournalDatabase.open(context,path.absolutePath)
        try {
            val store = JournalStore(db)
            val entry = store.speech(store.ensureDraft(),UUID.randomUUID().toString(),0,"Synthetic","entry",true,false)!!
            val archived = store.delete(entry,200)
            suspend fun record(item:JournalEntry):JSONObject {
                val row = requireNotNull(store.cloudRevision(item.id))
                val op = requireNotNull(row.localChange).mutationId
                val member = c.journalMember(scope,row,op,op,1,key,key,preparePhoto={ error("unexpected photo") })
                return c.openJournalText(scope,member,op,1,key,key)
            }
            val first = record(archived)
            check(first.getLong("deletedAt")==200L && first.getLong("createdUtcMillis")==entry.createdAt)
            val live = record(store.restore(archived))
            check(!live.has("deletedAt") && live.getLong("day")==entry.day && live.getString("id")==entry.id)
        } finally { db.close(); context.deleteDatabase(path.absolutePath) }
    }

    @Test fun sendConfirmedPhoto() = runBlocking<Unit> {
        val inst=InstrumentationRegistry.getInstrumentation()
        val context=inst.targetContext
        org.junit.Assume.assumeTrue(context.packageName=="com.jeerovan.comfer.journalqa" && BuildConfig.DEBUG)
        val stage=InstrumentationRegistry.getArguments().getString("journalStage")
        org.junit.Assume.assumeTrue(stage in setOf("hold","publish","purge","receive-replacement","reverse-edit","archive-purge","archive-receive","archived-creation"))
        val account=PlayBillingAccount(context)
        check(account.origin=="https://comfer-beta.tojeevansingh.workers.dev")
        val enrollment=LauncherEnrollment(context,account)
        val (scope,step)=enrollment.prepare()
        check(scope.covered && step==EnrollmentStep.Linked)
        val idFile=File(context.cacheDir,"hosted-journal-id")
        val store=JournalStore(JournalDatabase.get(context))
        val crypto=EnrollmentCrypto
        if(stage=="hold" && !idFile.exists()) {
            val fixture=inst.context.assets.open("companion-journal-photo.json").bufferedReader().use { JSONObject(it.readText()) }
            val key=ByteArray(32){it.toByte()}
            val jpeg=requireNotNull(crypto.openJournalRevision(EnrollmentScope("test","journal-fixture","qa",null),
                fixture.getJSONObject("member"),"d6d599e4-692d-4538-abb9-0758e4983559",0,key,key,
                photo=Base64.decode(fixture.getString("photo"),Base64.DEFAULT)).photo)
            val image="${UUID.randomUUID()}.jpg"
            JournalMedia(context).write(image,jpeg,false)
            val draft=store.saveDraft(store.ensureDraft().copy(image=image))
            val held=store.speech(draft,UUID.randomUUID().toString(),0,"Journal QA confirmed","caption",true,true)!!
            check(held.text=="Journal QA confirmed caption")
            idFile.writeText(held.id)
        }
        val id=idFile.readText()
        // Only the isolated QA reader makes this advertisement. Use the real
        // installation signature, minted for each request by its protected seed.
        val slot="comfer.enrollment.v1."+crypto.hex(crypto.tuple(account.origin,account.issuer,scope.owner,scope.account,scope.generation))
        val grant=requireNotNull(BillingSessionFile(context,slot,slot).read())
        check(grant.getBoolean("active"))
        val device=grant.getString("id")
        val seed=crypto.decode(grant.getString("seed"),32)
        val path="sync/feed"
        val body=JSONObject().put("version",1).put("generation",scope.generation).put("cursor",JSONObject.NULL)
            .put("noteSchemaVersion",2).put("journalReaderVersion",if(stage in setOf("purge","receive-replacement","reverse-edit","archive-purge","archive-receive","archived-creation")) 3 else 2)
        val ready=try { account.enrollmentRequest(path,body,scope.owner){ token ->
            val time=(System.currentTimeMillis()/1000).toString()
            val nonce=crypto.encode(crypto.fresh())
            val fields=arrayOf(scope.owner,scope.account,device,"POST","/v1/"+path,time,nonce,
                crypto.hex(body.toString().toByteArray()),crypto.hex(token.toByteArray()))
            mapOf("x-comfer-device" to device,"x-comfer-time" to time,"x-comfer-nonce" to nonce,
                "x-comfer-signature" to crypto.sign(seed,crypto.tuple("comfer",1,"device-request","comfer-sync-v1",*fields)))
        }.second.getBoolean("journalSyncReady") } finally { seed.fill(0) }
        if (stage == "archived-creation") {
            check(ready)
            val caption = "Journal QA archived before first upload"
            val oldCaption = "Journal QA expired before first upload"
            val age = 7L * 24 * 60 * 60 * 1000
            suspend fun fixture(text: String, deletedAt: Long): JournalEntry {
                store.dao.exportEntries().singleOrNull { it.text == text }?.let { return it }
                val sample = store.dao.exportEntries().single { it.text == "Journal QA after archived purge" }
                val image = "${UUID.randomUUID()}.jpg"
                val media = JournalMedia(context)
                media.write(image, media.read(requireNotNull(sample.image)), false)
                val key = "qa:" + UUID.randomUUID()
                val draft = store.saveDraft(JournalDraft(key = key, text = text, image = image))
                return store.delete(store.submit(draft),deletedAt)
            }
            val expired = fixture(oldCaption, System.currentTimeMillis() - age - 1000)
            check(!enrollment.publishJournalCreation(scope,expired.id))
            check(store.db.rawDao().links(expired.id).none { it.scope == slot })
            val archived = fixture(caption,System.currentTimeMillis() - 60_000)
            check(archived.deletedAt != null)
            check(enrollment.publishJournalCreation(scope,archived.id)) { "Eligible archived creation was held" }
            check(enrollment.publishJournalCreation(scope,archived.id))
            val link=store.db.rawDao().links(archived.id).single { it.scope==slot }
            check(link.cloudRevision==1L && link.localRevision==archived.revision)
            val expected = JSONObject().put("id",archived.id).put("expiredId",expired.id)
                .put("archivedAt",archived.deletedAt).put("createdAt",archived.createdAt).put("day",archived.day)
            File(context.cacheDir,"qa-archived-creation.json").writeText(expected.toString())

        } else if(stage=="archive-purge" || stage=="archive-receive"){
            val anchor=File(context.cacheDir,"qa-before-archive-purge-id")
            if(!anchor.exists()) {
                val previous=store.dao.exportEntries().single()
                check(previous.text=="Journal QA later Redmi edit")
                anchor.writeText(previous.id)
            }
            val previous=anchor.readText()
            if(stage=="archive-purge"){
                val row=store.dao.entry(previous)
                if(row!=null){
                    val archived=if(row.deletedAt==null) store.delete(row) else row
                    val link=store.db.rawDao().links(previous).single { it.scope==slot }
                    if(link.localRevision!=archived.revision)
                        check(enrollment.publishJournalCreation(scope,previous,link.cloudRevision))
                    check(store.dao.purge(previous,archived.revision)==1)
                }
                enrollment.publishJournalPurge(scope,previous)
            } else {
                val target=enrollment.reconcileJournalPurge(scope,previous)
                val item=requireNotNull(store.dao.entry(target))
                check(target!=previous && store.dao.entry(previous)==null && item.text=="Journal QA after archived purge")
                val fixture=inst.context.assets.open("companion-journal-photo.json").bufferedReader().use { JSONObject(it.readText()) }
                check(crypto.hex(JournalMedia(context).read(requireNotNull(item.image)))==fixture.getString("jpegSha256"))
                check(store.dao.exportEntries().single().id==target)
            }
        } else if(stage=="reverse-edit"){
            val targetFile=File(context.cacheDir,"journal-purge-reverse-id")
            val editor=store.dao.exportEntries().single()
            if(!targetFile.exists()) {
                check(editor.text=="Journal QA later confirmed edit")
                targetFile.writeText(editor.id)
            }
            val source=targetFile.readText()
            if(editor.id==source && editor.text!="Journal QA later Redmi edit"){
                store.saveEdit(editor,"Journal QA later Redmi edit",editor.image)
            }
            val replacement=enrollment.reconcileJournalPurge(scope,source)
            val new=requireNotNull(store.dao.entry(replacement))
            check(source!=replacement && store.dao.entry(source)==null && new.text=="Journal QA later Redmi edit")
            check(store.dao.exportEntries().single().id==replacement)
            check(enrollment.reconcileJournalPurge(scope,source)==replacement)
        } else if(stage=="receive-replacement"){
            val replacement=enrollment.reconcileJournalPurge(scope,id)
            val restored=requireNotNull(store.dao.entry(replacement))
            check(replacement!=id && restored.text=="Journal QA later confirmed edit" && restored.deletedAt==null)
            val fixture=inst.context.assets.open("companion-journal-photo.json").bufferedReader().use { JSONObject(it.readText()) }
            check(crypto.hex(JournalMedia(context).read(requireNotNull(restored.image)))==fixture.getString("jpegSha256"))
            check(store.dao.entry(id)==null && store.dao.exportEntries().size==1)
            check(enrollment.reconcileJournalPurge(scope,id)==replacement)
            check(store.dao.entry(replacement)==restored)
        } else if(stage=="purge") {
            val current=store.dao.entry(id)
            if(current!=null) {
                check(current.text=="Journal QA confirmed caption")
                if(current.deletedAt==null) {
                    check(enrollment.publishJournalCreation(scope,id))
                    store.delete(current)
                }
                val archived=requireNotNull(store.dao.entry(id))
                check(store.dao.purge(id,archived.revision)==1)
            }
            enrollment.publishJournalPurge(scope,id)
            check(store.db.rawDao().pendingPurge(slot,id)==null)
            check(store.dao.entry(id)==null)
        } else if(stage=="hold") {
            check(store.cloudRevision(id)==null && !enrollment.publishJournalCreation(scope,id))
        } else {
            check(stage=="publish" && ready)
            val held=requireNotNull(store.dao.entry(id))
            if(held.needsReview!=null) store.saveEdit(held,held.text,held.image)
            check(enrollment.publishJournalCreation(scope,id))
            check(enrollment.publishJournalCreation(scope,id))
        }
    }
}
