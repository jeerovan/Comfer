package com.jeerovan.comfer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class PrivateClipboard(private val clipboard: ClipboardManager) {
    private val handler = Handler(Looper.getMainLooper())
    private var expected: String? = null
    private val cleanup = Runnable { clear() }
    fun copy(value: String) {
        val clip = ClipData.newPlainText("Comfer recovery phrase", value)
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE",true) }
        clipboard.setPrimaryClip(clip)
        expected = value
        handler.removeCallbacks(cleanup)
        handler.postDelayed(cleanup,120000)
    }
    fun clear() {
        handler.removeCallbacks(cleanup)
        val saved = expected ?: return
        expected = null
        if (clipboard.primaryClip?.getItemAt(0)?.text?.toString() == saved) {
            if (android.os.Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
            else clipboard.setPrimaryClip(ClipData.newPlainText("",""))
        }
    }
}

/** The three destinations receive words only after the user selects that action. */
@Composable
internal fun RecoveryDelivery(words: String?, enabled: Boolean, visible: Boolean, report: (Int) -> Unit) {
    val context = LocalContext.current
    val clipboard = remember { PrivateClipboard(context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager) }
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<ByteArray?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val bytes = pending
        pending = null
        if (bytes != null) {
            if (uri == null) { bytes.fill(0); report(R.string.enrollment_cancelled) }
            else scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val resolver = context.contentResolver
                        requireNotNull(resolver.openOutputStream(uri,"wt")).use { it.write(bytes) }
                        val verified = requireNotNull(resolver.openInputStream(uri)).use { input ->
                            val read = ByteArray(bytes.size)
                            try {
                                var n = 0
                                while (n < read.size) {
                                    val count = input.read(read,n,read.size-n)
                                    if (count <= 0) break
                                    n += count
                                }
                                n == read.size && input.read() == -1 && read.contentEquals(bytes)
                            } finally { read.fill(0) }
                        }
                        check(verified)
                    }
                    report(R.string.enrollment_saved)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { report(R.string.enrollment_delivery_failed) }
                finally { bytes.fill(0) }
            }
        }
    }
    DisposableEffect(Unit) { onDispose { runCatching { clipboard.clear() }; pending?.fill(0); pending=null } }
    if (!visible) return
    Row {
        TextButton(enabled=enabled && words!=null && pending==null,onClick={
            runCatching { clipboard.copy(requireNotNull(words)) }.onSuccess { report(R.string.enrollment_copied) }.onFailure { report(R.string.enrollment_delivery_failed) }
        }) { Text(stringResource(android.R.string.copy)) }
        TextButton(enabled=enabled && words!=null && pending==null,onClick={
            pending=(requireNotNull(words)+"\n").toByteArray()
            try { pick.launch("Comfer-recovery-"+UUID.randomUUID()+".txt") }
            catch (_: Exception) { pending?.fill(0); pending=null; report(R.string.enrollment_delivery_failed) }
        }) { Text(stringResource(R.string.enrollment_save)) }
        TextButton(enabled=enabled && words!=null && pending==null,onClick={
            val intent=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,requireNotNull(words))
            try { context.startActivity(Intent.createChooser(intent,context.getString(R.string.enrollment_share))) }
            catch (_: Exception) { report(R.string.enrollment_delivery_failed) }
        }) { Text(stringResource(R.string.enrollment_share)) }
    }
}
