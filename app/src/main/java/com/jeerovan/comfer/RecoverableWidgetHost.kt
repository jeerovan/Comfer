package com.jeerovan.comfer

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.util.Log
import android.widget.RemoteViews

/** Keep a provider's broken collection from taking down Home during measurement. */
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

private class RecoverableWidgetHostView(context: Context) : AppWidgetHostView(context) {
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
            super.updateAppWidget(RemoteViews(context.packageName, 0))
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}
