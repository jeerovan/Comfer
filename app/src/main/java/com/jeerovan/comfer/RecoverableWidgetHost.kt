package com.jeerovan.comfer

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.RemoteViews
import java.util.IdentityHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/** Contain known provider failures during widget attachment and measurement. */
internal class RecoverableWidgetHost(
    context: Context,
    hostId: Int,
    private val onListeningEligibilityChanged: () -> Unit
) : AppWidgetHost(context, hostId) {
    // Track listener IDs rather than attached views. A cached or temporarily
    // detached widget still needs its provider updates. Bind cancellation can
    // delete an ID on IO, while the framework creates its view on Main.
    private val viewIds = mutableSetOf<Int>()
    val hasWidgetViews: Boolean get() = synchronized(viewIds) { viewIds.isNotEmpty() }

    override fun onCreateView(context: Context, appWidgetId: Int, appWidget: AppWidgetProviderInfo): AppWidgetHostView {
        val view = RecoverableWidgetHostView(context)
        val first = synchronized(viewIds) { viewIds.add(appWidgetId) && viewIds.size == 1 }
        if (first) onListeningEligibilityChanged()
        return view
    }

    override fun deleteAppWidgetId(appWidgetId: Int) {
        super.deleteAppWidgetId(appWidgetId)
        forgetView(appWidgetId)
    }

    // Android 11+ also reports IDs removed by the widget service itself.
    override fun onAppWidgetRemoved(appWidgetId: Int) {
        forgetView(appWidgetId)
    }

    private fun forgetView(appWidgetId: Int) {
        val last = synchronized(viewIds) { viewIds.remove(appWidgetId) && viewIds.isEmpty() }
        if (last) onListeningEligibilityChanged()
    }
}

// Allow a fresh update to overtake a blocked URI read without starting a thread per widget.
private val widgetInflationExecutor = Dispatchers.IO.limitedParallelism(2).asExecutor()

private class RecoverableWidgetHostView(context: Context) : AppWidgetHostView(context) {
    init {
        // Install before AppWidgetHost.createView delivers the first RemoteViews. Android
        // prepares image URIs on the executor, cancels superseded work and applies on Main.
        if (Build.VERSION.SDK_INT >= 26) setExecutor(widgetInflationExecutor)
    }

    // HONOR Gallery writes a privileged setting in this root's onAttachedToWindow.
    // Intercept before ViewGroup can attach it, including live updates to a visible host.
    private var photoReplacements: IdentityHashMap<View, View>? = null

    override fun addView(child: View, index: Int, params: ViewGroup.LayoutParams) {
        if (child.javaClass.name != "com.hihonor.gallery.app.widgetWonderful.WidgetWonderfulPhotoView") {
            super.addView(child, index, params)
            return
        }
        val fallback = errorView
        super.addView(fallback, index, params)
        // AppWidgetHostView remembers the original root and adds the next one before
        // removing the old one. Match by identity even for consecutive bad updates.
        val replacements = photoReplacements ?: IdentityHashMap<View, View>().also { photoReplacements = it }
        replacements[child] = fallback
    }

    override fun removeView(view: View?) {
        super.removeView(photoReplacements?.remove(view) ?: view)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        } catch (error: ArrayIndexOutOfBoundsException) {
            // Limit containment to the observed framework recycler failure. Do not
            // hide unrelated application bugs or change provider update ordering.
            if (error.stackTrace.none {
                    it.className == "android.widget.AbsListView\$RecycleBin" &&
                        it.methodName == "addScrapView"
                }) throw error
            Log.w("ComferWidgetHost", "Widget collection failed measurement; showing error view", error)
            // Like AOSP Launcher3's switchToErrorView, layout 0 asks the framework
            // to replace content AND reset its internal view mode. Removing children
            // ourselves would leave stale reapply state and break subsequent updates.
            // Keep the binding and placement; the next valid RemoteViews can recover.
            // This local error view must replace the broken child before the second measure.
            if (Build.VERSION.SDK_INT >= 26) setExecutor(null)
            try {
                super.updateAppWidget(RemoteViews(context.packageName, 0))
            } finally {
                if (Build.VERSION.SDK_INT >= 26) setExecutor(widgetInflationExecutor)
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}
