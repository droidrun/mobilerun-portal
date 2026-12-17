package com.mobilerun.portal.skydive

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.RemoteViews
import com.mobilerun.portal.R

/** Quick Settings tile: start a voice session, or stop the running one. */
class SkydiveTile : TileService() {
    companion object {
        fun refresh(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, SkydiveTile::class.java)) }
        }
    }

    private val listener = { render() }

    override fun onStartListening() {
        super.onStartListening()
        SkydiveState.addListener(listener)
        render()
    }

    override fun onStopListening() {
        SkydiveState.removeListener(listener)
        super.onStopListening()
    }

    private fun render() {
        val tile = qsTile ?: return
        val live = SkydiveService.active != null
        tile.state = when {
            !SkydiveStartActivity.supported() -> Tile.STATE_UNAVAILABLE
            live -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = getString(if (live) R.string.skydive_stop else R.string.skydive_tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = getString(R.string.skydive_tile_subtitle)
        tile.updateTile()
    }

    override fun onClick() {
        if (SkydiveService.active != null) {
            SkydiveService.stop(this)
            return
        }
        if (isLocked) unlockAndRun { launch() } else launch()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launch() {
        val start = SkydiveStartActivity.intent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, start, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(start)
        }
    }
}

/** Home screen widget: one tap starts a voice session, or stops the running one. */
class SkydiveWidget : AppWidgetProvider() {
    companion object {
        fun refresh(context: Context) {
            try {
                val provider = ComponentName(context, SkydiveWidget::class.java)
                val manager = AppWidgetManager.getInstance(context)
                if (manager.getAppWidgetIds(provider).isNotEmpty()) manager.updateAppWidget(provider, views(context))
            } catch (e: RuntimeException) {
                Log.w("SkydiveWidget", "Could not update the widget", e)
            }
        }

        fun requestPin(context: Context): Boolean {
            val manager = AppWidgetManager.getInstance(context)
            return manager.isRequestPinAppWidgetSupported &&
                manager.requestPinAppWidget(ComponentName(context, SkydiveWidget::class.java), null, null)
        }

        private fun views(context: Context): RemoteViews {
            val live = SkydiveService.active != null
            val tap = if (live) {
                PendingIntent.getService(context, 0, Intent(context, SkydiveService::class.java)
                    .setAction(SkydiveService.ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
            } else {
                PendingIntent.getActivity(context, 0, SkydiveStartActivity.intent(context), PendingIntent.FLAG_IMMUTABLE)
            }
            return RemoteViews(context.packageName, R.layout.widget_skydive).apply {
                setTextViewText(R.id.widget_skydive_label,
                    context.getString(if (live) R.string.skydive_stop else R.string.skydive_widget_start))
                setImageViewResource(R.id.widget_skydive_icon,
                    if (live) R.drawable.ic_skydive_stop else R.drawable.ic_skydive_mic)
                setOnClickPendingIntent(R.id.widget_skydive_root, tap)
            }
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, views(context))
    }
}
