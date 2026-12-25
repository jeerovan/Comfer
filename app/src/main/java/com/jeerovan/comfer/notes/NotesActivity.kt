package com.jeerovan.comfer.notes

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.jeerovan.comfer.R
import com.jeerovan.comfer.ui.theme.ComferTheme
import kotlinx.coroutines.*

class NotesActivity : AppCompatActivity() {
    private val model: NotesViewModel by viewModels()
    private var authenticating=false
    private var blocked by mutableStateOf(true)
    private var afterAuthentication:(()->Unit)?=null
    private var shareConsumed=false
    private val imagePicker=registerForActivityResult(ActivityResultContracts.GetContent()){uri->uri?.let(model::queueImage)}
    private val authenticate=registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if(result.resultCode==RESULT_OK) lifecycleScope.launch {
            try {
                com.jeerovan.comfer.ProtectionSession.completeAuthentication(this@NotesActivity)
                blocked=false; model.start(shared())
                val action=afterAuthentication; afterAuthentication=null; action?.invoke()
            } catch (error: Exception) {
                afterAuthentication=null
                android.widget.Toast.makeText(this@NotesActivity, com.jeerovan.comfer.localizedModuleMessage(resources,error.message), android.widget.Toast.LENGTH_LONG).show()
                finish()
            } finally { authenticating=false }
        } else { authenticating=false; afterAuthentication=null; finish() }
    }
    private fun shared():String? {
        if(shareConsumed||intent.action!=Intent.ACTION_SEND)return null
        shareConsumed=true
        return intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
    }
    private fun unlock(action:()->Unit = {}) {
        if(isFinishing || isDestroyed || authenticating)return
        if(NotesSession.unlocked()){action();return}
        val request=getSystemService(KeyguardManager::class.java).createConfirmDeviceCredentialIntent(getString(R.string.module_unlock_notes),getString(R.string.module_use_your_device_pin_pattern_or_password))
        if(request==null){model.error="Set a device PIN, pattern or password before protecting Notes.";return}
        afterAuthentication=action;authenticating=true;blocked=true;authenticate.launch(request)
    }
    private fun resumeNotes() { lifecycleScope.launch {
        val locked=withContext(Dispatchers.IO){NotesBackup.requiresAuthentication(this@NotesActivity)}
        if(isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))return@launch
        blocked=(locked || model.draft?.note?.protected == true)&&!NotesSession.unlocked()
        if(blocked){if(!authenticating)unlock()} else model.start(shared())
    } }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState);shareConsumed=savedInstanceState?.getBoolean("shareConsumed")?:false;enableEdgeToEdge()
        setContent { ComferTheme {
if (com.jeerovan.comfer.WorkspaceRemoval.locked) {
                com.jeerovan.comfer.WorkspaceRemoval.Notice(::finish)
                return@ComferTheme
            }
            val sensitive=blocked||model.sensitive
            SideEffect { if(sensitive)window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            LaunchedEffect(Unit) { while(true){delay(1000);if(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)&&!NotesSession.unlocked()&&model.sensitive&&!authenticating){model.background();resumeNotes()}} }
            NotesScreen(model,::finish, { action -> unlock(action) }, blocked,pickImage={imagePicker.launch("image/*")})
        } }
    }
    override fun onResume(){super.onResume();com.jeerovan.comfer.ProtectionSession.enter(this)}
    // Wait until Activity/Fragment lifecycle dispatch has reached RESUMED before checking it.
    override fun onPostResume(){super.onPostResume();if(!authenticating && !com.jeerovan.comfer.WorkspaceRemoval.locked)resumeNotes()}
    override fun onPause(){if(!authenticating && model.ready)model.retry();super.onPause()}
    private val networks by lazy { getSystemService(ConnectivityManager::class.java) }
    private var validatedNetwork: Network? = null
    private val connectivity = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val valid = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            runOnUiThread {
                if (valid && validatedNetwork != network && !blocked) model.requestNoteSync()
                if (valid) validatedNetwork = network else if (validatedNetwork == network) validatedNetwork = null
            }
        }
        override fun onLost(network: Network) {
            runOnUiThread { if (validatedNetwork == network) validatedNetwork = null }
        }
    }
    override fun onStart() {
        super.onStart()
        val active = networks.activeNetwork
        validatedNetwork = active?.takeIf { networks.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true }
        networks.registerDefaultNetworkCallback(connectivity)
    }
    override fun onStop(){networks.unregisterNetworkCallback(connectivity);com.jeerovan.comfer.ProtectionSession.leave(this);if(!authenticating){model.background();blocked=true};super.onStop()}
    override fun onSaveInstanceState(outState:Bundle){outState.putBoolean("shareConsumed",shareConsumed);super.onSaveInstanceState(outState)}
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);setIntent(intent);shareConsumed=false;resumeNotes()}
    companion object {
        fun open(context: Context): Boolean = com.jeerovan.comfer.launchInternalActivity(
            context, Intent(context, NotesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            ActivityOptions.makeCustomAnimation(context, R.anim.notification_inbox_enter, R.anim.notification_inbox_underlay).toBundle())
    }
}

