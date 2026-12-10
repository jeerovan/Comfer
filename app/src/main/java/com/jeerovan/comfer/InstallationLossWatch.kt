package com.jeerovan.comfer

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import kotlin.random.Random

/** Only restricted signatures are stored here. Polling never opens the Jeero session. */
internal object InstallationLossWatch {
    private const val registry = "comfer.loss.watches.v1"
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val crypto = EnrollmentCrypto
    private fun file(context: Context) = BillingSessionFile(context, registry, registry)
    fun wake() { changes.trySend(Unit) }

    @Synchronized fun remember(context: Context, origin: String, scope: EnrollmentScope, slot: String,
                                id: String, seed: ByteArray) {
        val store = file(context)
        val watches = store.read() ?: JSONObject()
        if (watches.optJSONObject(slot)?.optString("deviceId") == id) return
        val signature = crypto.sign(seed, crypto.tuple("comfer", 1, "loss-status", origin, scope.account, scope.generation, id))
        watches.put(slot, JSONObject().put("origin", origin).put("accountId", scope.account)
            .put("generation", scope.generation).put("deviceId", id).put("signature", signature))
        store.write(watches)
        wake()
    }

    @Synchronized private fun snapshot(context: Context) = file(context).read() ?: JSONObject()

    /** Recover the local enrollment namespace after an offline process restart. */
    @Synchronized fun activeNoteScope(context:Context, origin:String, slotFor:(String,String)->String):String? {
        val watches = snapshot(context)
        return watches.keys().asSequence().filter { slot ->
            val watch = watches.getJSONObject(slot)
            if (watch.getString("origin") != origin ||
                slotFor(watch.getString("accountId"),watch.getString("generation")) != slot) return@filter false
            val device = watch.getString("deviceId")
            if (UnassignedLoss.recorded(context,crypto.hex(crypto.tuple(slot,device)))) return@filter false
            val grant = BillingSessionFile(context,slot,slot).read()
            grant?.optBoolean("active") == true && grant.getString("id") == device
        }.singleOrNull()
    }

    fun check(context: Context, origin: String, http: BillingHttp = ::billingHttps,
              stop: () -> Unit = { android.os.Process.killProcess(android.os.Process.myPid()) }): Boolean {
        val watches = snapshot(context)
        var watched = false
        var failure: Exception? = null
        for (slot in watches.keys()) {
            val watch = watches.getJSONObject(slot)
            if (watch.getString("origin") != origin) continue
            watched = true
            try {
                val id = watch.getString("deviceId")
                val digest = crypto.hex(crypto.tuple(slot, id))
                val done = UnassignedLoss.completed(context, digest)
                if (!done) {
                    val challenge = crypto.encode(crypto.fresh())
                    val body = JSONObject().put("version",1).put("accountId",watch.getString("accountId"))
                        .put("generation",watch.getString("generation")).put("deviceId",id).put("challenge",challenge)
                    val reply = checkNotNull(http("$origin/v1/devices/loss-status", body, null,
                        mapOf("Authorization" to "Comfer-Loss " + watch.getString("signature"))))
                    check(reply.get("version") == 1 && reply.getString("challenge") == challenge && reply.get("reportedLost") is Boolean)
                    if (!reply.getBoolean("reportedLost")) continue
                }
                synchronized(this) {
                    val store = file(context)
                    val current = store.read() ?: return@synchronized
                    if (current.optJSONObject(slot)?.optString("deviceId") != id) return@synchronized
                    val grant = BillingSessionFile(context,slot,slot)
                    val saved = grant.read()
                    if (saved != null && saved.getString("id") != id) return@synchronized
                    if (UnassignedLoss.record(context,digest)) {
                        if (saved != null && saved.remove("ownerSigningSeed") != null) grant.write(saved)
                        stop()
                    } else {
                        grant.clear()
                        checkNotNull(context.noBackupFilesDir.listFiles())
                            .filter { it.name.startsWith("$slot.note.") }.forEach { check(it.delete()) }
                        current.remove(slot)
                        store.write(current)
                    }
                }
            } catch (error: Exception) { failure = error }
        }
        if (failure != null) throw failure
        return watched
    }

    fun start(context: Context, scope: CoroutineScope) {
        val origin = PlayBillingAccount.serviceOrigin
        scope.launch {
            var attempts = 0
            while (true) {
                val next = try {
                    val watched = check(context, origin)
                    attempts = 0
                    if (watched) 900_000L else null
                } catch (error: kotlinx.coroutines.CancellationException) { throw error }
                catch (_: Exception) {
                    (5_000L shl attempts.coerceAtMost(8)).coerceAtMost(900_000L).also {
                        attempts = (attempts + 1).coerceAtMost(8)
                    } + Random.nextLong(3_000)
                }
                if (next == null) changes.receive()
                else withTimeoutOrNull(next) { changes.receive() }
            }
        }
    }
}
