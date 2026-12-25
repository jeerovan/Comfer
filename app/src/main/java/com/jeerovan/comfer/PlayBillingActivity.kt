package com.jeerovan.comfer

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jeerovan.comfer.ui.theme.ComferTheme
import com.revenuecat.purchases.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val PUBLIC_SDK_KEY = "goog_alczWNGIWABONRuXvtRSKpPJFXi"

internal class PlayBillingModel(app: Application) : AndroidViewModel(app) {
    private val account = PlayBillingAccount(app)
    val enrollment = LauncherEnrollment(app,account)
    private var offer: com.revenuecat.purchases.Package? = null
    var busy by mutableStateOf(false); private set
    var signedIn by mutableStateOf(false); private set
    var sessionChecked by mutableStateOf(false); private set
    var codeSent by mutableStateOf(false); private set
    var subscribed by mutableStateOf<Boolean?>(null); private set
    var price by mutableStateOf<String?>(null); private set
    var message by mutableIntStateOf(0); private set
    var email by mutableStateOf(""); private set
    companion object { private val sdkLock = Mutex() }

    private fun runAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = 0
        viewModelScope.launch {
            try { sdkLock.withLock { action() } }
            catch (e: CancellationException) { throw e }
            catch (_: HomeSwitchPending) { HomeSwitchActivity.start(getApplication()) }
            catch (_: BillingSignInRequired) {
                sessionChecked=true; signedIn=false; subscribed=null; offer=null; price=null; codeSent=false
            } catch (e: BillingResponse) {
                message = when {
                    e.reason == "purchase_bound_elsewhere" -> R.string.billing_bound
                    e.status == 429 -> R.string.billing_later
                    !signedIn && codeSent && e.status in 400..403 -> R.string.billing_invalid_code
                    else -> R.string.billing_retry
                }
            } catch (e: PurchasesTransactionException) {
                if (!e.userCancelled) message=R.string.billing_store_unavailable
            } catch (_: PurchasesException) { message=R.string.billing_store_unavailable }
            catch (_: Exception) { message=R.string.billing_retry }
            finally { busy=false }
        }
    }
    private suspend fun sdk(): Purchases {
        val id=account.billingId()
        sessionChecked=true
        signedIn=true
        if (!Purchases.isConfigured) Purchases.configure(PurchasesConfiguration.Builder(getApplication(), PUBLIC_SDK_KEY).appUserID(id).build())
        val client=Purchases.sharedInstance
        if (client.appUserID != id) client.awaitLogIn(id)
        check(client.appUserID == id)
        return client
    }
    private suspend fun refreshCoverage() {
        subscribed=account.refresh()
        if (subscribed == true) (getApplication<Application>() as? ComferApp)?.requestWorkspaceSync()
    }
    private suspend fun load() {
        val client=sdk()
        offer=null; price=null
        refreshCoverage()
        if (subscribed != true) {
            val pkg=client.awaitOfferings().current?.annual
            if (pkg == null || pkg.product.id != "comfer_pro_1:yearly") {
                message=R.string.billing_store_unavailable
            } else { offer=pkg; price=pkg.product.price.formatted }
        }
    }
    fun open() = runAction { load() }
    fun send(address: String) = runAction { account.send(address.trim()); email=address.trim(); codeSent=true }
    fun useCode(address: String) { email=address.trim(); codeSent=true; message=0 }
    fun changeEmail() { email=""; codeSent=false; message=0 }
    fun verify(code: String) = runAction { account.signIn(email,code); codeSent=false; load() }
    fun signOut() = runAction { account.signOut(); signedIn=false; subscribed=null; offer=null; price=null; codeSent=false; email="" }
    fun purchase(activity: Activity) = runAction {
        val client=sdk()
        val selected=offer ?: return@runAction
        client.awaitPurchase(PurchaseParams.Builder(activity,selected).build())
        refreshCoverage()
        if (subscribed != true) message=R.string.billing_pending
    }
    fun restore() = runAction {
        sdk().awaitRestore()
        refreshCoverage()
        if (subscribed != true) message=R.string.billing_no_purchase
    }
}

class PlayBillingActivity : AppCompatActivity() {
    private val model by viewModels<PlayBillingModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            // A one-time email code must not be offered to password managers as a reusable credential.
            window.decorView.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        if (savedInstanceState == null || !model.busy) model.open()
        setContent {
            ComferTheme {
                Surface(modifier=Modifier.fillMaxSize()) {
                    var setup by remember { mutableStateOf(false) }
                    if (setup && model.signedIn) {
                        LauncherEnrollmentForm(model.enrollment) { setup=false; model.open() }
                        return@Surface
                    }
                    var email by remember { mutableStateOf(model.email) }
                    var code by remember { mutableStateOf("") }
                    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp, androidx.compose.ui.Alignment.Bottom)) {
                        Text(stringResource(R.string.billing_title),style=MaterialTheme.typography.headlineMedium)
                        if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (model.message != 0) Text(stringResource(model.message))
                        if (model.signedIn) {
                            model.subscribed?.let { Text(stringResource(if(it) R.string.billing_active else R.string.billing_inactive)) }
                            model.price?.takeIf { model.subscribed != true }?.let {
                                Button(onClick={model.purchase(this@PlayBillingActivity)},enabled=!model.busy) { Text(stringResource(R.string.billing_buy,it)) }
                            }
                            // Enrollment verifies membership independently of Play reconciliation.
                            if (BuildConfig.DEBUG) OutlinedButton(onClick={ setup=true },enabled=!model.busy) { Text(stringResource(R.string.enrollment_setup)) }
                            OutlinedButton(onClick=model::restore,enabled=!model.busy) { Text(stringResource(R.string.billing_restore)) }
                            TextButton(onClick=model::open,enabled=!model.busy) { Text(stringResource(R.string.billing_refresh)) }
                            TextButton(onClick=model::signOut,enabled=!model.busy) { Text(stringResource(R.string.billing_sign_out)) }
                        } else if (!model.sessionChecked) {
                            if (!model.busy) TextButton(onClick=model::open) { Text(stringResource(R.string.billing_refresh)) }
                        } else {
                            val verifying=model.codeSent && email.trim()==model.email
                            if (!verifying) OutlinedTextField(email,{email=it;code=""},singleLine=true,enabled=!model.busy,
                                label={Text(stringResource(R.string.billing_email))},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Email))
                            if (verifying) OutlinedTextField(code,{code=it.filter(Char::isDigit).take(6)},singleLine=true,enabled=!model.busy,
                                label={Text(stringResource(R.string.billing_code))},visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword))
                            Button(onClick={if (verifying) { model.verify(code);code="" } else model.send(email)},
                                enabled=!model.busy && (if(verifying) code.length==6 else android.util.Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches())) {
                                Text(stringResource(if(verifying) R.string.billing_sign_in else R.string.billing_send))
                            }
                            if (!verifying && android.util.Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches())
                                TextButton(onClick={ model.useCode(email) },enabled=!model.busy) { Text(stringResource(R.string.billing_have_code)) }
                            if (verifying) TextButton(onClick={email=""; code=""; model.changeEmail()},enabled=!model.busy) { Text(stringResource(R.string.billing_change_email)) }
                            if (verifying) TextButton(onClick={model.send(email)},enabled=!model.busy) { Text(stringResource(R.string.billing_resend)) }
                        }
                        TextButton(onClick={finish()}) { Text(stringResource(android.R.string.cancel)) }
                    }
                }
            }
        }
    }
}
