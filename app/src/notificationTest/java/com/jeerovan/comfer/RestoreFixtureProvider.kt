package com.jeerovan.comfer

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.RemoteViews

/** Disabled until the installed launcher test makes a missing provider available. */
class RestoreFixtureProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { render(context, manager, it) }
    }
    companion object {
        fun render(context: Context, manager: AppWidgetManager, id: Int) {
            val view = RemoteViews(context.packageName, android.R.layout.simple_list_item_1)
            view.setTextViewText(android.R.id.text1, "Fixture ready")
            manager.updateAppWidget(id, view)
        }
    }
}

class RestoreFixtureConfiguration : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0)
        check(id > 0)
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        setContentView(Button(this).apply {
            text = "Finish test widget"
            setOnClickListener {
                RestoreFixtureProvider.render(context, AppWidgetManager.getInstance(context), id)
                setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                finish()
            }
        })
    }
}
