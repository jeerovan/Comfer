package com.jeerovan.comfer

import android.app.KeyguardManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.GeneralSecurityException

/** Disposable credentialed emulator only. Stop the process between stages.
 * The only exported test value is an encrypted synthetic challenge. */
class LossProtectedRootTest {
    @Test fun protectedRoot() = runBlocking<Unit> {
        val stage = InstrumentationRegistry.getArguments().getString("rootStage")
        assumeTrue(stage in listOf("prepare", "erased", "reopen"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(app.packageName == "com.jeerovan.comfer.privacyqa" && BuildConfig.DEBUG &&
            Build.HARDWARE.startsWith("ranchu"))
        check(app.getSystemService(KeyguardManager::class.java).isDeviceSecure)
        withTimeout(30_000) { StartupCoordinator.awaitReady() }
        val dir = app.noBackupFilesDir
        val root = File(dir, "protected-content.key")
        val copies = listOf(root, File(dir, "protected-content.key.bak"), File(dir, "protected-content.key.new"))
        val prior = File(app.cacheDir, "old-root-test")
        val next = File(app.cacheDir, "new-root-test")
        val run = InstrumentationRegistry.getArguments().getString("round") ?: "test"
        val digest = EnrollmentCrypto.hex(EnrollmentCrypto.tuple(run, "loss-protected-key"))
        val scope = "comfer.enrollment.v1." + "7".repeat(64)
        val namespace = "journals"
        val identity = "synthetic"
        val message = "probe".toByteArray()
        when (stage) {
            "prepare" -> {
                check(!UnassignedLoss.recorded(app, digest))
                ProtectionSession.completeAuthentication(app)
                prior.writeBytes(ProtectionSession.seal(message, namespace, identity))
                check(ProtectionSession.open(prior.readBytes(), namespace, identity).contentEquals(message))
                ProtectionSession.lock()
                check(root.length() == 60L)
                copies.drop(1).forEach { root.copyTo(it, overwrite = true) }
                check(UnassignedLoss.record(app, digest, lossSlot = scope))
            }
            "erased" -> {
                check(UnassignedLoss.completed(app, digest))
                check(copies.none { it.exists() }) { "Wrapped protected content key survived cleanup" }
                ProtectionSession.completeAuthentication(app)
                try {
                    ProtectionSession.open(prior.readBytes(), namespace, identity)
                    error("Retired root still usable")
                } catch (_: GeneralSecurityException) { }
                next.writeBytes(ProtectionSession.seal(message, namespace, identity))
                ProtectionSession.lock()
                check(root.length() == 60L)
            }
            "reopen" -> {
                ProtectionSession.completeAuthentication(app)
                check(ProtectionSession.open(next.readBytes(), namespace, identity).contentEquals(message))
                ProtectionSession.lock()
                check(prior.delete() && next.delete())
            }
        }
    }
}
