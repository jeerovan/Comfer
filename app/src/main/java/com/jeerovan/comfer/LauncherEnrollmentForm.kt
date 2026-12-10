package com.jeerovan.comfer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class Form { Loading, New, Show, Recover, Billing, Renew, Linked, Retry }

@Composable
internal fun LauncherEnrollmentForm(client: LauncherEnrollment, close: () -> Unit) {
    var view by remember { mutableStateOf(Form.Loading) }
    var words by remember { mutableStateOf("") }
    var typed by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf<EnrollmentScope?>(null) }
    var devices by remember { mutableStateOf(emptyList<LauncherEnrollment.NamedDevice>()) }
    var enteringTrustWords by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    var foreground by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var revision by remember { mutableIntStateOf(0) }
    val coroutine = rememberCoroutineScope()
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _,event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                foreground=false; devices=emptyList(); enteringTrustWords=false; revision++; words=""; typed=""; scope=null; busy=false
            }
            if (event == Lifecycle.Event.ON_RESUME) foreground=true
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(revision,foreground) {
        if (!foreground) return@LaunchedEffect
        view=Form.Loading; message=0; busy=true
        try {
            val (session,step)=client.prepare()
            scope=session
            view=when(step) {
                EnrollmentStep.New -> Form.New
                EnrollmentStep.Recover -> Form.Recover
                EnrollmentStep.Billing -> Form.Billing
                EnrollmentStep.Renew -> Form.Renew
                EnrollmentStep.Linked -> Form.Linked
            }
        } catch (e: CancellationException) { throw e }
        catch (error: BillingResponse) {
            view=Form.Retry
            message=when(error.reason) {
                "device_reported_lost" -> R.string.enrollment_reported_lost
                "account_protection_pending" -> R.string.enrollment_protection_pending
                else -> R.string.enrollment_retry
            }
        }
        catch (_: Exception) { view=Form.Retry; message=R.string.enrollment_retry }
        finally { busy=false }
    }
    LaunchedEffect(view, foreground, revision) {
        val session = scope ?: return@LaunchedEffect
        if (view != Form.Linked || !foreground) return@LaunchedEffect
        val attempt = revision
        try {
            val complete = client.syncAfterEnrollment(session) { foreground && revision == attempt }
            if (foreground && revision == attempt) message = if (complete) R.string.notes_merge_verified else R.string.notes_merge_pending
        } catch (cancel:CancellationException) { throw cancel }
          catch (error:Exception) { if (foreground && revision == attempt) message=mergeError(error) }
    }
    BackHandler(onBack=close)
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement=Arrangement.spacedBy(14.dp,androidx.compose.ui.Alignment.Bottom)) {
        Text(stringResource(R.string.enrollment_setup),style=MaterialTheme.typography.headlineMedium)
        if (message!=0) Text(stringResource(message))
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        when(view) {
            Form.Loading -> Unit
            Form.New -> {
                Text(stringResource(R.string.enrollment_explain))
                Button(enabled=!busy,onClick={
                    busy=true
                    val attempt=revision
                    coroutine.launch {
                        try {
                            val generated=client.newWords(requireNotNull(scope))
                            if (attempt==revision) { words=generated; view=Form.Show }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { if(attempt==revision) { view=Form.Retry; message=R.string.enrollment_retry } }
                        finally { if(attempt==revision) busy=false }
                    }
                }) { Text(stringResource(R.string.enrollment_show)) }
            }
            Form.Show,Form.Recover -> {
                if (view == Form.Show) {
                    Text(stringResource(R.string.enrollment_keep))
                    if(foreground) Text(words,style=MaterialTheme.typography.bodyLarge)

                } else {
                    Text(stringResource(R.string.enrollment_recover))
                    OutlinedTextField(typed,{typed=it},enabled=foreground && !busy,label={Text(stringResource(R.string.enrollment_words))},
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),
                        visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
                }
                Button(enabled=foreground && !busy && (if (view==Form.Show) words.isNotBlank() else typed.isNotBlank()),onClick={
                    val session=scope ?: return@Button
                    val phrase=if(view==Form.Show) words else typed.trim()
                    typed=""
                    val attempt=revision
                    busy=true; message=0
                    coroutine.launch {
                        try {
                            client.acknowledge(session,phrase)
                            if(attempt==revision) { words=""; typed=""; view=Form.Billing }
                        } catch (e: CancellationException) { throw e }
                        catch (_: WrongRecoveryWords) { if(attempt==revision) message=R.string.enrollment_wrong }
                        catch (_: Exception) {
                            if(attempt==revision) { words=""; typed=""; view=Form.Retry; message=R.string.enrollment_retry }
                        } finally { if(attempt==revision) busy=false }
                    }
                }) { Text(stringResource(if(view==Form.Show) R.string.enrollment_written else R.string.enrollment_link)) }
            }
            Form.Billing, Form.Renew -> {
                val session=scope
                Text(stringResource(when {
                    view == Form.Renew -> R.string.enrollment_renew
                    session?.covered == true -> R.string.enrollment_active
                    else -> R.string.enrollment_requires_plan
                }))
                if (session?.covered==true) Button(enabled=!busy,onClick={
                    busy=true; message=0
                    val attempt=revision
                    coroutine.launch {
                        try {
                            client.registerReviewed(session)
                            if(attempt==revision) view=Form.Linked
                        } catch(e: CancellationException) { throw e }
                        catch(_: Exception) { if(attempt==revision) {view=Form.Retry; message=R.string.enrollment_retry} }
                        finally { if(attempt==revision) busy=false }
                    }
                }) { Text(stringResource(R.string.enrollment_add)) }
                else Button(onClick=close) { Text(stringResource(R.string.billing_title)) }
            }
            Form.Linked -> Text(stringResource(R.string.enrollment_linked))
            Form.Retry -> Button(onClick={revision++}) { Text(stringResource(R.string.billing_refresh)) }
        }
        val session = scope
        if ((view == Form.Linked || view == Form.Renew) && session?.deviceDirectory == true) {
            TextButton(enabled=!busy,onClick={
                val attempt=revision
                busy=true; message=0
                coroutine.launch {
                    try {
                        val result=client.devices(session)
                        if (attempt==revision) devices=result
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { if (attempt==revision) message=R.string.enrollment_retry }
                    finally { if (attempt==revision) busy=false }
                }
            }) { Text(stringResource(R.string.sync_devices_title)) }
            if (devices.isNotEmpty() && session.ownerProof == true) Text(stringResource(R.string.sync_device_trusted))
            if (devices.isNotEmpty() && session.ownerProof == false) {
                if (!enteringTrustWords) {
                    TextButton(enabled=!busy,onClick={ enteringTrustWords=true }) { Text(stringResource(R.string.sync_trust_device)) }
                } else {
                    Text(stringResource(R.string.sync_trust_explain))
                    OutlinedTextField(typed,{typed=it},enabled=foreground && !busy,
                        label={Text(stringResource(R.string.enrollment_words))},
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),
                        visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
                    Button(enabled=foreground && !busy && typed.isNotBlank(),onClick={
                        val phrase=typed.trim()
                        typed=""; busy=true; message=0
                        val attempt=revision
                        coroutine.launch {
                            try {
                                client.trustDevice(session,phrase)
                                if (attempt==revision) enteringTrustWords=false
                            } catch (e: CancellationException) { throw e }
                            catch (_: WrongRecoveryWords) { if (attempt==revision) message=R.string.enrollment_wrong }
                            catch (_: Exception) { if (attempt==revision) message=R.string.enrollment_retry }
                            finally { if (attempt==revision) busy=false }
                        }
                    }) { Text(stringResource(R.string.sync_trust_confirm)) }
                }
            }
            for (device in devices) {
                val suffix = device.id.take(8)
                ListItem(headlineContent={ Text(device.name ?: stringResource(R.string.sync_device_unnamed)) },
                    supportingContent={ Text(if (device.current) stringResource(R.string.sync_device_current,suffix) else suffix) })
            }
        }
        RecoveryDelivery(words.takeIf { foreground && view==Form.Show && it.isNotEmpty() },!busy && view==Form.Show,view==Form.Show) { message=it }
        TextButton(onClick=close) { Text(stringResource(if(view==Form.Linked) android.R.string.ok else android.R.string.cancel)) }
    }
}

private fun mergeError(e:Exception):Int = when(e) {
    is BillingResponse -> if (e.requiresNotesUpgrade) R.string.notes_sync_update_required else R.string.notes_merge_retry
    is com.jeerovan.comfer.notes.NotesConflict -> R.string.notes_merge_changed
    is com.jeerovan.comfer.notes.UnsupportedNotesMerge -> R.string.notes_merge_unsupported
    is com.jeerovan.comfer.notes.NotesLocked -> R.string.notes_merge_locked
    else -> R.string.notes_merge_retry
}

