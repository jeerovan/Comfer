package com.jeerovan.comfer

import android.content.ContextWrapper
import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class RegistrationReplacementTest {
    @get:Rule val compose = createComposeRule()

    @Test fun keepAllDoesNotRequestDirectoryOrRemove() = exercise(false)
    @Test fun replacementRequiresConfirmationAndCanCancelLoss() = exercise(true)

    // Both installations use the real enrollment client. The second resumes
    // at Add this device, with recovery review already saved on this device.
    private fun exercise(replace: Boolean) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(app.cacheDir, "registration-" + UUID.randomUUID())
        val owner = "test-" + UUID.randomUUID()
        val account = UUID.randomUUID().toString()
        val generation = UUID.randomUUID().toString()
        var root: JSONObject? = null
        val devices = mutableListOf<String>()
        val loads = AtomicInteger()
        val removals = AtomicInteger()
        val reports = AtomicInteger()
        val http: BillingHttp = { url, body, _, headers ->
            val reply = JSONObject().put("version", 1)
            when {
                url.endsWith("/get-session") -> reply
                    .put("user", JSONObject().put("id",owner).put("emailVerified",true))
                    .put("session", JSONObject().put("userId",owner).put("expiresAt",Instant.now().plusSeconds(300).toString()))
                url.endsWith("/token") -> {
                    val claims = JSONObject().put("sub",owner).put("exp",Instant.now().epochSecond + 300)
                    val payload = Base64.encodeToString(claims.toString().toByteArray(),Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                    reply.put("token","fixture.$payload.fixture")
                }
                url.endsWith("/prepare") -> reply.put("accountId",account).put("generation",generation)
                    .put("root",root ?: JSONObject.NULL).put("deviceDirectory",true)
                url.endsWith("/root") || url.endsWith("/devices") -> {
                    val id = requireNotNull(body).getJSONObject("device").getString("id")
                    assertEquals(id,headers["x-comfer-device"])
                    if (root == null) root = body.getJSONObject("root")
                    devices.add(id)
                    reply.put("accountId",account).put("generation",generation).put("deviceId",id)
                        .put("lossReporting",headers["x-comfer-protection-version"]=="1")
                }
                url.endsWith("/directory") -> {
                    loads.incrementAndGet()
                    val list = JSONArray()
                    for (id in devices.sorted()) list.put(JSONObject().put("id",id)
                        .put("name",if (id==devices.first()) "Previous phone" else "Current phone"))
                    reply.put("devices",list)
                }
                url.endsWith("/remove") -> {
                    assertEquals(devices.first(),body!!.getString("targetDeviceId"))
                    removals.incrementAndGet()
                    reply.put("status","removed").put("deviceId",devices.first())
                }
                url.endsWith("/report-loss") -> {
                    reports.incrementAndGet()
                    error("Unexpected report")
                }
                else -> error("Unexpected route")
            }
        }
        fun client(label: String): LauncherEnrollment {
            val session = object : BillingRecordStore {
                var saved = JSONObject().put("owner",owner).put("credential","fixture")
                override fun read() = JSONObject(saved.toString())
                override fun write(value: JSONObject) { saved = value }
                override fun clear() { saved = JSONObject() }
            }
            val context = object : ContextWrapper(app) {
                override fun getNoBackupFilesDir() = File(folder,label).apply { mkdirs() }
            }
            return LauncherEnrollment(context,PlayBillingAccount(session,http))
        }
        val next = client("joining")
        try {
            runBlocking {
                val first = client("first")
                val (initial, _) = first.prepare()
                val words = first.newWords(initial)
                first.acknowledge(initial,words)
                first.registerReviewed(initial)
                val (join, step) = next.prepare()
                assertEquals(EnrollmentStep.Recover,step)
                next.acknowledge(join,words)
            }
            compose.setContent { LauncherEnrollmentForm(next) {} }
            fun press(text: String) {
                compose.waitUntil(15000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
                compose.onNodeWithText(text).performScrollTo().performClick()
            }
            press(app.getString(R.string.enrollment_add))
            press(app.getString(if (replace) R.string.replace_device else R.string.keep_all_devices))
            if (replace) {
                press(app.getString(R.string.sync_device_remove))
                compose.onNode(isToggleable()).assertIsEnabled().performClick()
                compose.onNodeWithText(app.getString(R.string.protect_report)).assertExists()
                press(app.getString(android.R.string.cancel))
                assertEquals(0,removals.get())
                press(app.getString(R.string.sync_device_remove))
                compose.onNode(isToggleable()).assertIsOff()
                press(app.getString(R.string.sync_device_remove))
                compose.waitUntil(10000) { removals.get() == 1 &&
                    compose.onAllNodesWithText("Previous phone").fetchSemanticsNodes().isEmpty() }
            }
            assertEquals(if (replace) 1 else 0,loads.get())
            assertEquals(if (replace) 1 else 0,removals.get())
            assertEquals(0,reports.get())
        } finally {
            folder.deleteRecursively()
        }
    }
}
