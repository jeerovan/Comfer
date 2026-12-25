package com.jeerovan.comfer

import android.net.LocalServerSocket
import androidx.test.core.app.ActivityScenario
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** Explicit disposable-only test. The host validates fresh ownership, counts,
 * and one-shot authorization before supplying a separate verification code. */
class HostedReverseResetTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun reverse() {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("reverseStage")
        org.junit.Assume.assumeTrue(stage == "login" || stage == "consent")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(BuildConfig.DEBUG && BuildConfig.COMFER_LAYOUT_SYNC &&
            app.packageName == "com.jeerovan.comfer.privacyqa")
        runBlocking { withTimeout(30_000) { StartupCoordinator.awaitReady() } }
        val account = PlayBillingAccount(app)
        val client = LauncherEnrollment(app, account)
        check(client.creationScope() == null)
        val marker = File(app.cacheDir, "reverse-bridge")
        val socket = "comfer-qa-" + UUID.randomUUID()
        fun button(id: Int) = ui.onNodeWithText(app.getString(id))
        fun awaitLabel(id: Int) {
            ui.waitUntil(90_000) {
                ui.onAllNodesWithText(app.getString(id)).fetchSemanticsNodes().size == 1
            }
        }
        fun press(id: Int) {
            ui.waitUntil(90_000) {
                ui.onAllNodes(hasText(app.getString(id)) and isEnabled())
                    .fetchSemanticsNodes().size == 1
            }
            button(id).performScrollTo().assertIsEnabled().performClick()
        }
        LocalServerSocket(socket).use { server ->
            try {
                marker.writeText(socket)
                server.accept().use { peer ->
                    check(peer.peerCredentials.uid == 2000)
                    peer.soTimeout = 140_000
                    val input = peer.inputStream.bufferedReader()
                    val output = peer.outputStream.bufferedWriter()
                    fun ask(action: String): String {
                        output.write(action)
                        output.newLine()
                        output.flush()
                        return requireNotNull(input.readLine())
                    }
                    if (stage == "login") {
                        val signedIn = account.localOwner()
                        val address = ask("identity")
                        check(address.matches(Regex("[a-z0-9._-]+[+]comfer-home-[a-f0-9]+@gmail[.]com")))
                        runBlocking {
                            if (signedIn == null) {
                                account.send(address)
                                account.signIn(address, ask("login"))
                            } else {
                                check(account.resetEmail(signedIn) == address)
                            }
                            check(ask("cover " + account.billingId()) == "ok")
                        }
                    } else {
                        val owner = requireNotNull(account.localOwner())
                        val (scope, step) = runBlocking { client.prepare() }
                        check(step == EnrollmentStep.Recover && scope.resetOwner == owner)
                        check(ask("owner " + scope.account) == "ok")
                        ActivityScenario.launch(PlayBillingActivity::class.java).use {
                            press(R.string.enrollment_setup)
                            press(R.string.reset_sync_lost)
                            awaitLabel(R.string.reset_sync_warning)
                            awaitLabel(R.string.reset_sync_local)
                            check(ask("ready") == "send")
                            press(R.string.reset_sync_send)
                            awaitLabel(R.string.reset_sync_confirm)
                            button(R.string.reset_sync_confirm).assertIsNotEnabled()
                            val code = ask("verify")
                            check(code.matches(Regex("[0-9]{6}")))
                            ui.onNode(hasSetTextAction()).performTextInput(code)
                            press(R.string.reset_sync_confirm)
                            awaitLabel(R.string.enrollment_show)
                            check(account.localOwner() == owner && client.creationScope() == null)
                        }
                        check(ask("preserved") == "ok")
                    }
                }
            } finally { marker.delete() }
        }
    }
}
