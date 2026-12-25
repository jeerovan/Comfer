package com.jeerovan.comfer

import android.net.LocalServerSocket
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** Disposable beta pair only. The host must verify both installation IDs before confirmation. */
class HostedOrdinaryReplacementTest {
    @get:Rule val compose = createComposeRule()

    @Test fun registration() = runBlocking<Unit> {
        val phase = InstrumentationRegistry.getArguments().getString("ordinaryPair")
        assumeTrue(phase == "seed" || phase == "replace")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(BuildConfig.DEBUG && android.os.Build.HARDWARE.startsWith("ranchu"))
        check(app.packageName == "com.jeerovan.comfer.privacyqa" &&
            PlayBillingAccount.serviceOrigin == "https://comfer-beta.tojeevansingh.workers.dev")
        withTimeout(60000) { StartupCoordinator.awaitReady() }
        val account = PlayBillingAccount(app)
        val client = LauncherEnrollment(app, account)
        check(account.localOwner() == null && client.creationScope() == null)
        val marker = File(app.cacheDir, "ordinary-bridge")
        val socketName = "comfer-qa-" + UUID.randomUUID()
        LocalServerSocket(socketName).use { server ->
            try {
                marker.writeText(socketName)
                server.accept().use { peer ->
                    check(peer.peerCredentials.uid == 2000)
                    peer.soTimeout = 180000
                    val input = peer.inputStream.bufferedReader()
                    val output = peer.outputStream.bufferedWriter()
                    fun ask(command: String): String {
                        output.write(command)
                        output.newLine()
                        output.flush()
                        return requireNotNull(input.readLine())
                    }
                    val email = ask("identity")
                    check(email.matches(Regex("jeerovan[+]comfer-home-[a-f0-9]+@gmail[.]com")))
                    account.send(email)
                    account.signIn(email, ask("otp"))
                    val expected = ask("pilot " + account.billingId())
                    val (scope, step) = client.prepare()
                    check(scope.account == expected && scope.covered && scope.deviceDirectory)
                    if (phase == "seed") {
                        check(step == EnrollmentStep.New)
                        val words = client.newWords(scope)
                        check(ask("remember $words") == "ok")
                        client.acknowledge(scope, words)
                        client.registerReviewed(scope)
                        val self = client.devices(scope).single()
                        check(self.current && ask("seeded " + self.id) == "ok")
                    } else {
                        check(step == EnrollmentStep.Recover)
                        val target = ask("target")
                        check(UUID.fromString(target).toString() == target)
                        fun press(id: Int) {
                            val label = app.getString(id)
                            compose.waitUntil(90000) {
                                compose.onAllNodesWithText(label).fetchSemanticsNodes().size == 1
                            }
                            compose.onNodeWithText(label).performScrollTo().assertIsEnabled().performClick()
                        }
                        compose.setContent { LauncherEnrollmentForm(client) {} }
                        compose.waitUntil(60000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
                        compose.onNode(hasSetTextAction()).performTextReplacement(ask("recover"))
                        press(R.string.enrollment_link)
                        press(R.string.enrollment_add)
                        press(R.string.replace_device)
                        val suffix = target.take(8)
                        compose.waitUntil(90000) { compose.onAllNodesWithText(suffix).fetchSemanticsNodes().size == 1 }
                        val (registered, state) = client.prepare()
                        check(state == EnrollmentStep.Linked && registered.account == expected)
                        val rows = client.devices(registered)
                        val here = rows.single { it.current }.id
                        check(rows.single { !it.current }.id == target && !registered.canReport)
                        fun choose() {
                            compose.onNodeWithText(suffix).assertExists()
                            press(R.string.sync_device_remove)
                            compose.onNode(isToggleable()).assertIsOff().assertIsNotEnabled()
                        }
                        choose()
                        press(android.R.string.cancel)
                        check(client.devices(registered) == rows)
                        check(ask("canceled $expected $here $target") == "ok")
                        choose()
                        check(ask("confirm $expected $here $target") == "remove")
                        press(R.string.sync_device_remove)
                        compose.waitUntil(90000) { compose.onAllNodesWithText(suffix).fetchSemanticsNodes().isEmpty() }
                        compose.onNodeWithText(app.getString(R.string.enrollment_linked)).assertExists()
                        check(client.devices(registered).single().let { it.current && it.id == here })
                        check(ask("removed") == "ok")
                    }
                }
            } finally {
                marker.delete()
            }
        }
    }
}
