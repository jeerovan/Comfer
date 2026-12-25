package com.jeerovan.comfer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import android.os.Process
import android.view.WindowManager

/** Only this private Activity runs in :home_switch. Wait for the old process
 * (and all its open databases) to exit before launching the new owner's UI. */
internal class HomeSwitchActivity : Activity() {
    companion object {
        fun start(context: Context) {
            val stop = Messenger(Handler(Looper.getMainLooper()) {
                Process.killProcess(Process.myPid())
                true
            })
            context.startActivity(Intent(context, HomeSwitchActivity::class.java)
                .putExtra("stop",stop)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val stop = intent.getParcelableExtra<Messenger>("stop") ?: return finish()
        val main = Handler(Looper.getMainLooper())
        val restart = Runnable {
            if (!isFinishing && !isDestroyed) {
                startActivity(Intent(this, PlayBillingActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            }
        }
        try {
            stop.binder.linkToDeath({ main.post(restart) }, 0)
            stop.send(android.os.Message.obtain())
        } catch (_: android.os.DeadObjectException) {
            main.post(restart)
        }
    }
}
