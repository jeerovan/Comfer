package com.hihonor.gallery.app.widgetWonderful

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout
import android.widget.RemoteViews
import java.util.concurrent.atomic.AtomicInteger

/** Isolated stand-in for the failing root. Record attachment without writing any settings. */
@RemoteViews.RemoteView
class WidgetWonderfulPhotoView(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    init { inflated.incrementAndGet() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached.incrementAndGet()
    }

    companion object {
        val inflated = AtomicInteger()
        val attached = AtomicInteger()
    }
}
