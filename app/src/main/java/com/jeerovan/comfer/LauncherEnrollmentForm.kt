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

private enum class Form { Loading, New, Show, Recover, Reset, Code, Replace, VerifyChange, Billing, Renew, Linked, Retry }

@Composable
internal fun LauncherEnrollmentForm(client: LauncherEnrollment, close: () -> Unit) {
    var view by remember { mutableStateOf(Form.Loading) }
    var words by remember { mutableStateOf("") }
    var typed by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf<EnrollmentScope?>(null) }
    var devices by remember { mutableStateOf(emptyList<LauncherEnrollment.NamedDevice>()) }
    var offerReplacement by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<String?>(null) }
    var enteringTrustWords by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    var foreground by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var codeScope by remember { mutableStateOf<Pair<String,String>?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    val coroutine = rememberCoroutineScope()
    var lost by remember { mutableStateOf(false) }
    var challenge by remember { mutableStateOf<List<String>?>(null) }
    var approved by remember { mutableStateOf<List<String>?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val prompt = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { reply ->
        approved = challenge.takeIf { reply.resultCode == android.app.Activity.RESULT_OK }
        challenge = null
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _,event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                foreground=false; approved=null; lost=false; removing=null; devices=emptyList(); enteringTrustWords=false; revision++; words=""; typed=""; scope=null; busy=false
            }
            if (event == Lifecycle.Event.ON_RESUME) foreground=true
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(revision,foreground) {
        if (!foreground) return@LaunchedEffect
        offerReplacement=false
        view=Form.Loading; message=0; busy=true
        try {
            val (session,step)=client.prepare()
            scope=session
            view=when(step) {
                EnrollmentStep.New -> Form.New
                EnrollmentStep.Recover -> if (session.resetOwner != null &&
                    codeScope == (session.owner to session.generation)) Form.Code else Form.Recover
                EnrollmentStep.Billing -> Form.Billing
                EnrollmentStep.Renew -> Form.Renew
                EnrollmentStep.Linked -> Form.Linked
            }
        } catch (e: CancellationException) { throw e }
        catch (error: BillingResponse) {
            view=Form.Retry
            message=when(error.reason) {
                "retirement_pending" -> R.string.reset_sync_pending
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
    // Android pauses the activity during credential verification. Resume
    // through normal membership first and bind the result to the exact loss.
    LaunchedEffect(approved,foreground,scope,view) {
        val target=approved ?: return@LaunchedEffect
        val session=scope ?: return@LaunchedEffect
        if(!foreground || view !in listOf(Form.Linked,Form.Renew)) return@LaunchedEffect
        if(target!=listOf(session.owner,session.account,session.generation,session.reported)) {
            approved=null
            return@LaunchedEffect
        }
        val attempt=revision
        busy=true
        try {
            val result=client.replacementWords(session) { foreground && attempt==revision }
            if(foreground && attempt==revision) { words=result; view=Form.Replace }
        } catch (e:CancellationException) { throw e }
        catch (_:Exception) { if(attempt==revision) message=R.string.enrollment_retry }
        finally { approved=null; if(attempt==revision) busy=false }
    }
    fun protect(confirm:Boolean) {
        val session=scope ?: return
        val code=if(confirm) typed else null
        typed="";words="";busy=true;message=0
        val attempt=revision
        coroutine.launch {
            try {
                val complete=client.protect(session,code) { foreground && attempt==revision }
                if(foreground && attempt==revision) {
                    if(complete) {
                        message=R.string.protect_done
                        view=if(session.covered) Form.Linked else Form.Renew
                    } else view=Form.VerifyChange
                }
            } catch (e:CancellationException) { throw e }
            catch (_:Exception) {
                if(attempt==revision) { message=R.string.protect_retry;view=Form.Retry }
            } finally { if(attempt==revision) busy=false }
        }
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
                if (view == Form.Recover && scope?.resetOwner != null) {
                    TextButton(enabled=!busy,onClick={ typed="";message=0;view=Form.Reset }) {
                        Text(stringResource(R.string.reset_sync_lost))
                    }
                }
            }
            Form.Replace -> {
                Text(stringResource(R.string.enrollment_keep))
                if(foreground) Text(words,style=MaterialTheme.typography.bodyLarge)
                Button(enabled=!busy && foreground && words.isNotEmpty(),onClick={ protect(false) }) {
                    Text(stringResource(R.string.protect_saved))
                }
            }
            Form.VerifyChange -> {
                Text(stringResource(R.string.protect_code))
                OutlinedTextField(typed,{ typed=it.filter { ch -> ch in '0'..'9' }.take(6) },
                    enabled=foreground && !busy,label={Text(stringResource(R.string.reset_sync_code))},
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword,autoCorrectEnabled=false),
                    visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
                Button(enabled=foreground && !busy && typed.length==6,onClick={protect(true)}) {
                    Text(stringResource(R.string.protect_confirm))
                }
                TextButton(enabled=foreground && !busy,onClick={protect(false)}) { Text(stringResource(R.string.reset_sync_resend)) }
            }
            Form.Reset, Form.Code -> {
                val confirming = view == Form.Code
                Text(stringResource(R.string.reset_sync_title),style=MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.reset_sync_warning))
                Text(stringResource(R.string.reset_sync_local))
                if (confirming) {
                    OutlinedTextField(typed,{ typed=it.filter { ch -> ch in '0'..'9' }.take(6) },
                        enabled=foreground && !busy,label={Text(stringResource(R.string.reset_sync_code))},
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword,autoCorrectEnabled=false),
                        visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
                }
                Button(enabled=foreground && !busy && (!confirming || typed.length==6),onClick={
                    val session=scope ?: return@Button
                    val code=typed
                    val attempt=revision
                    fun current()=foreground && attempt==revision
                    busy=true;message=0;typed=""
                    coroutine.launch {
                        try {
                            if (confirming) {
                                client.confirmReset(session,code,::current)
                                if(current()) { codeScope=null;revision++ }
                            } else {
                                client.requestResetCode(session,::current)
                                if(current()) { codeScope=session.owner to session.generation;view=Form.Code }
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                          catch (error: Exception) {
                            if(current()) {
                                if (confirming && error is BillingResponse && error.status in listOf(400,401)) {
                                    message=R.string.reset_sync_retry
                                } else {
                                    message=if(confirming) R.string.reset_sync_unknown else R.string.enrollment_retry
                                    view=Form.Retry;codeScope=null
                                }
                            }
                        } finally { if(current()) busy=false }
                    }
                }) { Text(stringResource(if(confirming) R.string.reset_sync_confirm else R.string.reset_sync_send)) }
                if (confirming) TextButton(enabled=!busy,onClick={ codeScope=null;typed="";message=0;view=Form.Reset }) {
                    Text(stringResource(R.string.reset_sync_resend))
                }
                TextButton(enabled=!busy,onClick={ codeScope=null;typed="";message=0;view=Form.Recover }) {
                    Text(stringResource(android.R.string.cancel))
                }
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
                            if(attempt==revision) {
                                offerReplacement=session.root != null && session.ownerProof == true
                                view=Form.Linked
                            }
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
            if (offerReplacement) {
                Text(stringResource(R.string.replace_device_explain))
                TextButton(enabled=!busy,onClick={ offerReplacement=false }) {
                    Text(stringResource(R.string.keep_all_devices))
                }
            }
            TextButton(enabled=foreground && !busy,onClick={
                val attempt=revision
                busy=true; message=0
                coroutine.launch {
                    try {
                        removing=null
                        val result=client.devices(session)
                        if (attempt==revision) {
                            devices=result
                            offerReplacement=false
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { if (attempt==revision) message=R.string.enrollment_retry }
                    finally { if (attempt==revision) busy=false }
                }
            }) { Text(stringResource(if (offerReplacement) R.string.replace_device else R.string.sync_devices_title)) }
            if (devices.isNotEmpty() && devices.all { it.current }) Text(stringResource(R.string.no_other_devices))
            if(session.needsPhrase) Text(stringResource(R.string.protect_adopt))
            if(session.reported!=null && session.lossReporting && session.ownerProof==true) {
                Text(stringResource(R.string.protect_pending))
                Button(enabled=foreground && !busy && challenge==null,onClick={
                    @Suppress("DEPRECATION")
                    val intent=context.getSystemService(android.app.KeyguardManager::class.java)
                        .createConfirmDeviceCredentialIntent(context.getString(R.string.protect_reveal),null)
                    if(intent==null) message=R.string.protect_lock else {
                        challenge=listOf(session.owner,session.account,session.generation,requireNotNull(session.reported))
                        try { prompt.launch(intent) } catch (_:Exception) { challenge=null;message=R.string.protect_lock }
                    }
                }) { Text(stringResource(R.string.protect_reveal)) }
            }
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
                val canRemove = !device.current && session.ownerProof == true
                ListItem(headlineContent={ Text(device.name ?: stringResource(R.string.sync_device_unnamed)) },
                    supportingContent={ Text(if (device.current) stringResource(R.string.sync_device_current,suffix) else suffix) },
                    trailingContent={
                        if (canRemove && removing != device.id) {
                            TextButton(enabled=!busy,onClick={ lost=false;removing=device.id }) {
                                Text(stringResource(R.string.sync_device_remove))
                            }
                        }
                    })
                if (canRemove && removing == device.id) {
                    val reporting=lost && session.canReport
                    Text(stringResource(if(reporting) R.string.protect_warning else R.string.sync_device_remove_explain))
                    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked=reporting,onCheckedChange={lost=it},enabled=session.canReport && !busy)
                        Text(stringResource(if(session.canReport) R.string.protect_lost else R.string.sync_device_lost_disabled))
                    }
                    Row {
                        TextButton(onClick={ removing=null }) { Text(stringResource(android.R.string.cancel)) }
                        Button(enabled=foreground && !busy,onClick={
                            val attempt=revision
                            removing=null; busy=true; message=0
                            coroutine.launch {
                                try {
                                    client.removeDevice(session,device.id,reporting)
                                    if (attempt==revision) devices=devices.filterNot { it.id==device.id }
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { if (attempt==revision) message=R.string.sync_device_remove_retry }
                                finally { if (attempt==revision) busy=false }
                            }
                        }) { Text(stringResource(if(reporting) R.string.protect_report else R.string.sync_device_remove)) }
                    }
                }
            }
        }
        val delivering=view==Form.Show || view==Form.Replace
        RecoveryDelivery(words.takeIf { foreground && delivering && it.isNotEmpty() },!busy && delivering,delivering) { message=it }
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

