package com.jeerovan.comfer

import android.net.LocalServerSocket
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Requires the physical device credential. Never include secrets in assertions or runner arguments. */
class RecoveryPromptTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val c = EnrollmentCrypto
    private fun id() = UUID.randomUUID().toString()
    private fun optIn(mode: String) {
        assumeTrue(BuildConfig.DEBUG && app.packageName == "com.jeerovan.comfer.privacyqa" &&
            InstrumentationRegistry.getArguments().getString("protectionCheck") == mode)
        ui.runOnUiThread { ui.activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    private fun press(label: Int) {
        val matcher = hasText(app.getString(label)) and isEnabled()
        ui.waitUntil(60_000) { ui.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
        ui.onNode(matcher).performScrollTo().performClick()
    }
    private fun grant(context: android.content.Context, account: PlayBillingAccount, s: EnrollmentScope): BillingSessionFile {
        val slot = "comfer.enrollment.v1." + c.hex(c.tuple(account.origin, account.issuer, s.owner, s.account, s.generation))
        return BillingSessionFile(context, slot, slot)
    }
    private fun reveal(store: BillingSessionFile): String {
        press(R.string.protect_reveal)
        val marker = File(app.cacheDir, "rotation-ready")
        marker.writeText("approval")
        try {
            ui.waitUntil(90_000) { store.read()?.has("protection") == true }
            val raw = c.decode(store.read()!!.getJSONObject("protection").getString("entropy"), 32)
            val dictionary = app.assets.open("sync/bip39-english.txt").bufferedReader().use { it.readLines() }
            val phrase = try { c.words(raw, dictionary) } finally { raw.fill(0) }
            check(phrase.split(" ").size == 24)
            ui.waitUntil(10_000) { ui.onAllNodesWithText(phrase).fetchSemanticsNodes().size == 1 }
            return phrase
        } finally { marker.delete() }
    }

    // ListItem merges the supporting short ID into its semantics. Match the
    // exact row and require uniqueness before opening the destructive choice.
    private fun reportFromDirectory(target: String, authorize: () -> Unit) {
        val suffix = target.take(8)
        press(R.string.sync_devices_title)
        val row = hasText(suffix)
        val remove = hasText(app.getString(R.string.sync_device_remove)) and hasAnyAncestor(row)
        ui.waitUntil(45_000) { ui.onAllNodes(row).fetchSemanticsNodes().size == 1 }
        fun selectLoss() {
            ui.onNode(remove).performScrollTo().performClick()
            ui.onNode(isToggleable()).assertIsOff().performScrollTo().performClick()
            ui.onNode(isToggleable()).assertIsOn()
            ui.onNodeWithText(app.getString(R.string.protect_warning)).assertExists()
        }
        selectLoss()
        // Inline Cancel precedes the footer Cancel on the lapsed screen.
        ui.onAllNodesWithText(app.getString(android.R.string.cancel)).onFirst().performScrollTo().performClick()
        ui.onNode(remove).assertExists()
        ui.onNode(isToggleable()).assertDoesNotExist()
        selectLoss()
        authorize()
        press(R.string.protect_report)
        ui.waitUntil(60_000) {
            ui.onAllNodesWithText(app.getString(R.string.protect_pending)).fetchSemanticsNodes().size == 1
        }
        ui.onNode(row).assertDoesNotExist()
    }

    @Test fun cancelAndRetry() {
        optIn("prompt")
        val folder = File(app.cacheDir, "prompt-" + id())
        fun directory(name: String) = File(folder, name).apply { mkdirs() }
        val context = object : android.content.ContextWrapper(app) {
            override fun getNoBackupFilesDir() = directory("private")
            override fun getFilesDir() = directory("files")
            override fun getCacheDir() = directory("cache")
        }
        val owner = id()
        val workspace = id()
        val generation = id()
        val target = id()
        val checks = AtomicInteger()
        var device = ""
        var root = JSONObject()
        val session = object : BillingRecordStore {
            var data = JSONObject().put("owner", owner).put("credential", "fixture")
            override fun read() = JSONObject(data.toString())
            override fun write(value: JSONObject) { data = value }
            override fun clear() { data = JSONObject() }
        }
        var prepared: String? = null
        var accepted = false
        val reports = AtomicInteger()
        val other = id()
        val http: BillingHttp = { url, body, _, headers ->
            val response = JSONObject().put("version", 1)
            when {
                url.endsWith("/get-session") -> response.put("user", JSONObject().put("id", owner)
                    .put("emailVerified", true).put("email", "qa@example.test"))
                    .put("session", JSONObject().put("userId", owner).put("expiresAt", Instant.now().plusSeconds(3600).toString()))
                url.endsWith("/token") -> response.put("token", "fixture." + c.encode(JSONObject().put("sub", owner)
                    .put("exp", Instant.now().epochSecond + 3600).toString().toByteArray()) + ".fixture")
                url.endsWith("/email-otp/send-verification-otp") -> response
                url.endsWith("/sign-in/email-otp") -> response.put("user", JSONObject()
                    .put("id", owner).put("emailVerified", true)).put("sessionCredential", "fresh-fixture")
                url.endsWith("/sign-out") -> response.put("success", true)
                url.endsWith("/protection/prepare") || url.endsWith("/protection/confirm") -> {
                    val digest = c.hex(requireNotNull(body).toString().toByteArray())
                    if (url.endsWith("/confirm")) {
                        check(prepared == digest && !accepted)
                        accepted = true
                        root = body.getJSONObject("root")
                    } else prepared = digest
                    response.put("accountId", workspace).put("generation", generation)
                        .put("requestId", body.getString("requestId")).put("keyEpoch", 2)
                        .put("proposalDigest", digest).put("state", if (accepted) "accepted" else "prepared")
                }
                url.endsWith("/prepare") && device.isNotEmpty() -> throw BillingResponse(403, "access_denied")
                url.endsWith("/prepare") -> response.put("accountId", workspace).put("generation", generation).put("root", JSONObject.NULL)
                url.endsWith("/root") -> {
                    root = body!!.getJSONObject("root")
                    device = body.getJSONObject("device").getString("id")
                    response.put("accountId", workspace).put("generation", generation).put("deviceId", device)
                }
                url.endsWith("/inspect") -> response.put("deviceDirectory", true).put("recovery", JSONObject()
                    .put("accountId", workspace).put("generation", generation).put("ownershipPublicKey", root.getString("ownershipPublicKey")))
                url.endsWith("/directory") -> {
                    val rows = org.json.JSONArray()
                    for (entry in listOf(device, target, other).sorted()) {
                        rows.put(JSONObject().put("id", entry).put("name", "Same name"))
                    }
                    response.put("devices", rows).put("next", JSONObject.NULL)
                }
                url.endsWith("/report-loss") -> {
                    check(body!!.getString("targetDeviceId") == target && reports.incrementAndGet() == 1)
                    response.put("accountId", workspace).put("generation", generation).put("deviceId", target)
                        .put("status", "lost_or_stolen").put("lossEpoch", 1)
                }
                url.endsWith("/membership") -> {
                    check(headers["x-comfer-device"] == device && headers.containsKey("x-comfer-ownership"))
                    checks.incrementAndGet()
                    response.put("accountId", workspace).put("generation", generation).put("deviceId", device)
                        .put("status", "active").put("ownerProof", true).put("lossReporting", true)
                    if (accepted) response.put("keyEpoch", 2)
                    else if (reports.get() == 0) response
                    else response.put("protectionRequired", JSONObject().put("deviceId", target).put("keyEpoch", 1))
                }
                else -> error("Unexpected fixture route")
            }
        }
        val account = PlayBillingAccount(session, http)
        val client = LauncherEnrollment(context, account)
        try {
            val s = runBlocking {
                val scope = client.prepare().first
                client.acknowledge(scope, client.newWords(scope))
                client.registerReviewed(scope)
                scope
            }
            val store = grant(context, account, s)
            val before = store.read()!!
            ui.setContent { LauncherEnrollmentForm(client) {} }
            reportFromDirectory(target) { check(reports.get() == 0) }
            check(reports.get() == 1)
            press(R.string.protect_reveal)
            val initial = checks.get()
            cancelDeviceCredentialPrompt(ui) { checks.get() > initial }
            check(!store.read()!!.has("protection"))
            check(ui.onAllNodesWithText(app.getString(R.string.protect_saved)).fetchSemanticsNodes().isEmpty())
            reveal(store)
            val after = store.read()!!
            for (key in listOf("master", "identity", "id", "ownerSigningSeed")) check(before.getString(key) == after.getString(key))
            press(R.string.protect_saved)
            ui.waitUntil(20_000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
            ui.onNode(hasSetTextAction()).performTextInput("000000")
            press(R.string.protect_confirm)
            ui.waitUntil(30_000) {
                ui.onAllNodesWithText(app.getString(R.string.protect_done)).fetchSemanticsNodes().size == 1
            }
            val committed = store.read()!!
            check(accepted && !committed.has("protection") && committed.getInt("epoch") == 2)
            check(committed.getString("id") == device && committed.getString("identity") == before.getString("identity"))
            check(committed.getString("ownerSigningSeed") != before.getString("ownerSigningSeed"))
            check(runBlocking { LauncherEnrollment(context, account).prepare().first.ownerProof } == true)
        } finally { folder.deleteRecursively() }
    }

    private fun moduleDatabases() = listOf(
        com.jeerovan.comfer.notes.NotesDatabase.get(app),
        com.jeerovan.comfer.tasks.TaskDatabase.get(app),
        com.jeerovan.comfer.journals.JournalDatabase.get(app),
    )

    // Only on an explicitly disposable, freshly enrolled target. No changes
    // to normal module rows, device records, sync state or the cleanup journal.
    private fun seedLossTarget() {
        check(InstrumentationRegistry.getArguments().getString("lossTarget") == "fresh")
        check(!File(app.noBackupFilesDir, "reported-installations").exists() ||
            File(app.noBackupFilesDir, "reported-installations").listFiles()?.isEmpty() == true)
        moduleDatabases().forEach { database ->
            val db = database.openHelper.writableDatabase
            db.execSQL("CREATE TABLE reverse_loss_canary (payload TEXT)")
            db.execSQL("INSERT INTO reverse_loss_canary VALUES ('unsent synthetic edit')")
            db.query("SELECT count(*) FROM reverse_loss_canary").use {
                check(it.moveToFirst() && it.getInt(0) == 1)
            }
        }
        File(app.noBackupFilesDir, "journal-media/reverse-loss-canary").apply {
            parentFile?.mkdirs()
            writeText("synthetic media")
        }
        File(app.noBackupFilesDir, "reverse-unrelated").writeText("keep")
    }

    @Test fun verifyReportedTargetAfterLauncherRestart() {
        optIn("verify")
        check(File(app.noBackupFilesDir, "reverse-unrelated").readText() == "keep")
        check(!File(app.noBackupFilesDir, "journal-media/reverse-loss-canary").exists())
        val receipts = requireNotNull(File(app.noBackupFilesDir, "reported-installations").listFiles())
        check(receipts.count { it.extension == "done" } == 1)
        check(receipts.none { it.extension == "pending" })
        check(PlayBillingAccount(app).localOwner() == null)
        moduleDatabases().forEach { database ->
            database.openHelper.readableDatabase.query(
                "SELECT name FROM sqlite_master WHERE name='reverse_loss_canary'"
            ).use { check(!it.moveToFirst()) }
        }
    }

    /** Opt-in bridge for a disposable beta installation. Only the ADB shell may connect. */
    @Test fun hosted() {
        optIn("hosted")
        check(PlayBillingAccount.serviceOrigin == "https://comfer-beta.tojeevansingh.workers.dev")
        val name = "comfer-qa-" + id()
        val marker = File(app.cacheDir, "rotation-bridge")
        LocalServerSocket(name).use { server ->
            marker.writeText(name)
            try {
                server.accept().use { peer ->
                    check(peer.peerCredentials.uid == 2000)
                    peer.soTimeout = 600_000
                    val input = peer.inputStream.bufferedReader()
                    val output = peer.outputStream.bufferedWriter()
                    fun ask(request: String): String {
                        output.write(request + "\n")
                        output.flush()
                        return checkNotNull(input.readLine())
                    }
                    runBlocking {
                        val account = PlayBillingAccount(app)
                        val client = LauncherEnrollment(app, account)
                        val pilot = UUID.fromString(ask("pilot")).toString()
                        val action = ask("action")
                        if (action == "start") {
                            check(account.localOwner() == null)
                            val address = ask("address")
                            check(address.matches(Regex("jeerovan[+]comfer-home-[a-f0-9]+@gmail[.]com")))
                            account.send(address)
                            account.signIn(address, ask("code"))
                        }
                        if (action in listOf("start", "register")) {
                            check(ask("cover " + account.billingId()) == "ok")
                            val s = client.prepare().first
                            check(s.account == pilot && s.root == null)
                            val words = client.newWords(s)
                            client.acknowledge(s, words)
                            check(ask("root " + words) == "ok")
                            client.registerReviewed(s)
                        }
                        val s = client.prepare().first
                        check(s.account == pilot && s.ownerProof == true)
                        val store = grant(app, account, s)
                        val before = store.read()!!
                        if (action == "start" &&
                            InstrumentationRegistry.getArguments().getString("lossTarget") == "fresh") {
                            seedLossTarget()
                        }
                        val target = ask("ready " + before.getString("id"))
                        if (target == "end") return@runBlocking
                        ui.setContent { LauncherEnrollmentForm(client) {} }
                        if (s.reported == null) {
                            check(action == "report" && s.canReport)
                            val match = client.devices(s).single { it.id.take(8) == target.take(8) }
                            check(match.id == target && !match.current)
                            reportFromDirectory(target) { check(ask("authorize " + target) == "once") }
                        } else {
                            check(s.reported == target)
                        }
                        check(ask("pending") == "ok")
                        val phrase = reveal(store)
                        check(ask("words " + phrase) == "ok")
                        press(R.string.protect_saved)
                        ui.waitUntil(60_000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
                        ui.onNode(hasSetTextAction()).performTextInput(ask("code"))
                        press(R.string.protect_confirm)
                        ui.waitUntil(90_000) {
                            ui.onAllNodesWithText(app.getString(R.string.enrollment_linked)).fetchSemanticsNodes().size == 1
                        }
                        val after = store.read()!!
                        check(after.getInt("epoch") == before.optInt("epoch", 1) + 1 && !after.has("protection") && after.getString("id") == before.getString("id"))
                        check(ask("confirmed") == "ok")
                    }
                }
            } finally { marker.delete() }
        }
    }
}
