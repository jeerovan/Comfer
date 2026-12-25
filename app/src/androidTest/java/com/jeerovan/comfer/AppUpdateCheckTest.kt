package com.jeerovan.comfer

import android.os.Handler
import android.os.Looper
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import com.google.android.play.core.install.model.InstallErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HomeUpdateTriggerTest {
    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val play = FakeAppUpdateManager(context)
    private val requests = AtomicInteger()
    private val listeners = AtomicInteger()
    private val manager = object : AppUpdateManager by play {
        override fun getAppUpdateInfo(): Task<AppUpdateInfo> {
            requests.incrementAndGet()
            return play.appUpdateInfo
        }

        override fun registerListener(listener: InstallStateUpdatedListener) {
            play.registerListener(listener)
            listeners.incrementAndGet()
        }
    }
    private val handler = AppUpdateHandler(context) { manager }
    private val host = SnackbarHostState()

    @Test fun checkWaitsForTheFirstLoadedCounterAndAcceptsZero() {
        val state = mutableStateOf(LauncherSettingsUiState())
        compose.setContent {
            AutoUpdateManager(host, state.value.shouldAppUpdatePromptUserCounter, handler)
        }
        compose.waitUntil(5_000) { listeners.get() == 1 }
        compose.waitForIdle()
        assertEquals("Do not submit with placeholder settings", 0, requests.get())

        // Zero can be a real saved value during the prompt cooldown.
        compose.runOnIdle { state.value = state.value.copy(shouldAppUpdatePromptUserCounter = 0) }
        compose.waitUntil(5_000) { requests.get() == 1 }
        compose.runOnIdle { state.value = state.value.copy(monochrome = true) }
        compose.waitForIdle()
        assertEquals(1, requests.get())
        compose.runOnIdle { state.value = state.value.copy(shouldAppUpdatePromptUserCounter = 1) }
        compose.waitUntil(5_000) { requests.get() == 2 }
        assertEquals(1, listeners.get())
    }

    @Test fun settingsArrivingAfterPauseOnlyTriggerWhenHomeReturns() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val state = mutableStateOf(LauncherSettingsUiState())
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AutoUpdateManager(host, state.value.shouldAppUpdatePromptUserCounter, handler)
            }
        }
        compose.waitUntil(5_000) { listeners.get() == 1 }
        compose.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            state.value = state.value.copy(shouldAppUpdatePromptUserCounter = 1)
        }
        compose.waitForIdle()
        assertEquals("A paused Home should not check with Play", 0, requests.get())
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.waitUntil(5_000) { requests.get() == 1 }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        compose.runOnIdle { state.value = state.value.copy(shouldAppUpdatePromptUserCounter = 2) }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.DESTROYED }
        compose.waitForIdle()
        assertEquals("A discarded Home should not start another request", 1, requests.get())
    }
}

class AppUpdateCheckTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun homeCanHandleInputWhilePlayStartsAndDeliverThePromptOnMain() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mainResponded = CountDownLatch(1)
        val callback = CountDownLatch(1)
        val createdOnMain = AtomicBoolean()
        val callbackOnMain = AtomicBoolean()
        val oldTime = PreferenceManager.getString(context, PreferenceManager.APP_UPDATE_PROMPT_TIME, null)
        PreferenceManager.setAppUpdatePromptTime(context, 0)
        val handler = AppUpdateHandler(context) {
            createdOnMain.set(Looper.myLooper() == Looper.getMainLooper())
            object : FakeAppUpdateManager(it) {
                override fun getAppUpdateInfo(): Task<AppUpdateInfo> {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return super.getAppUpdateInfo()
                }
            }.apply { setUpdateAvailable(100, AppUpdateType.FLEXIBLE) }
        }
        try {
            val job = launch(Dispatchers.Main) {
                handler.checkForUpdate({
                    callbackOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                    callback.countDown()
                }, { error("Unexpected downloaded prompt") })
            }
            assertTrue("Home started the availability check", entered.await(5, TimeUnit.SECONDS))
            Handler(Looper.getMainLooper()).post { mainResponded.countDown() }
            val responsive = mainResponded.await(2, TimeUnit.SECONDS)
            release.countDown()
            withTimeout(5_000) { job.join() }
            assertTrue("Home must handle input while Play is starting the request", responsive)
            assertEquals(false, createdOnMain.get())
            assertTrue(callback.await(5, TimeUnit.SECONDS))
            assertTrue(callbackOnMain.get())
        } finally {
            release.countDown()
            PreferenceManager.setString(context, PreferenceManager.APP_UPDATE_PROMPT_TIME, oldTime)
        }
    }

    private suspend fun prompt(handler: AppUpdateHandler): String? = withContext(Dispatchers.Main) {
        var result: String? = null
        handler.checkForUpdate({ result = "available" }, { result = "downloaded" })
        result
    }

    @Test fun failedOrUnavailableCheckCanRetryWhenPlayOffersAnUpdate() = runBlocking {
        val fake = FakeAppUpdateManager(context)
        val handler = AppUpdateHandler(context) { fake }
        val oldTime = PreferenceManager.getString(context, PreferenceManager.APP_UPDATE_PROMPT_TIME, null)
        try {
            PreferenceManager.setAppUpdatePromptTime(context, 0)
            assertEquals(null, prompt(handler))
            fake.setUpdateAvailable(100, AppUpdateType.FLEXIBLE)
            fake.setInstallErrorCode(InstallErrorCode.ERROR_API_NOT_AVAILABLE)
            assertEquals(null, prompt(handler))
            fake.setInstallErrorCode(InstallErrorCode.NO_ERROR)
            assertEquals("available", prompt(handler))
        } finally {
            PreferenceManager.setString(context, PreferenceManager.APP_UPDATE_PROMPT_TIME, oldTime)
        }
    }

    @Test fun downloadedUpdateIsShownEvenDuringPromptCooldown() = runBlocking {
        val fake = FakeAppUpdateManager(context)
        val handler = AppUpdateHandler(context) { fake }
        val oldTime = PreferenceManager.getString(context, PreferenceManager.APP_UPDATE_PROMPT_TIME, null)
        try {
            fake.setUpdateAvailable(100, AppUpdateType.FLEXIBLE)
            handler.saveLastPromptTime()
            assertEquals(null, prompt(handler))
            // Simulate Play accepting and downloading a flexible update on a previous visit.
            fake.startUpdateFlowForResult(fake.appUpdateInfo.result, AppUpdateType.FLEXIBLE,
                { _, _, _, _, _, _, _ -> }, 1)
            fake.userAcceptsUpdate()
            fake.downloadStarts()
            fake.downloadCompletes()
            assertEquals("downloaded", prompt(handler))
        } finally {
            PreferenceManager.setString(context, PreferenceManager.APP_UPDATE_PROMPT_TIME, oldTime)
        }
    }

    @Test fun leavingHomeWhilePlayIsCheckingDiscardsTheLateResult() = runBlocking {
        val entered = CountDownLatch(1)
        val pending = TaskCompletionSource<AppUpdateInfo>()
        val fake = object : FakeAppUpdateManager(context) {
            override fun getAppUpdateInfo(): Task<AppUpdateInfo> {
                entered.countDown()
                return pending.task
            }
        }
        val handler = AppUpdateHandler(context) { fake }
        val reported = AtomicBoolean()
        val job = launch(Dispatchers.Main) {
            handler.checkForUpdate({ reported.set(true) }, { reported.set(true) })
            reported.set(true)
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { job.cancelAndJoin() }
            pending.setResult(FakeAppUpdateManager(context).appUpdateInfo.result)
            withContext(Dispatchers.Main) { assertEquals(false, reported.get()) }
        } finally {
            job.cancel()
            pending.trySetResult(FakeAppUpdateManager(context).appUpdateInfo.result)
        }
    }
}
