package com.mm.radio.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.RemoteViews
import com.mm.radio.MainActivity
import com.mm.radio.R
import com.mm.radio.RadioService
import com.mm.radio.data.ArtworkLoader
import com.mm.radio.player.PlayerState

/**
 * MX 桌面插件：封面 + 台名 + 上一台/播放暂停/下一台。
 * 点封面/台名打开 APP 主界面。
 * 状态由 RadioService 在台切换/播放状态变化时调用 updateAll() 刷新；
 * 插件自身的按钮发广播回这里，再转给 RadioService 执行。
 */
class RadioWidgetProvider : AppWidgetProvider() {

    companion object {
        private const val TAG = "RadioWidget"
        const val ACTION_WIDGET_TOGGLE = "com.mm.radio.widget.TOGGLE"
        const val ACTION_WIDGET_NEXT = "com.mm.radio.widget.NEXT"
        const val ACTION_WIDGET_PREV = "com.mm.radio.widget.PREV"
        const val ACTION_WIDGET_OPEN = "com.mm.radio.widget.OPEN"

        /** RadioService / MainActivity 在播放状态变化时调用，刷新全部插件实例。 */
        fun updateAll(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val ids = appWidgetManager.getAppWidgetIds(
                ComponentName(context, RadioWidgetProvider::class.java)
            )
            if (ids.isEmpty()) return
            val state = PlayerState.state.value
            val station = state.station
            val views = RemoteViews(context.packageName, R.layout.widget_radio)
            if (station == null) {
                views.setTextViewText(R.id.widget_station_name, "MX")
                views.setTextViewText(R.id.widget_status, "点按打开，选台收听")
                views.setImageViewResource(R.id.widget_play_pause, R.drawable.ic_play)
                ArtworkLoader.appIconBitmap(context)?.let {
                    views.setImageViewBitmap(R.id.widget_artwork, it)
                }
            } else {
                views.setTextViewText(R.id.widget_station_name, station.name)
                val status = when {
                    state.isBuffering -> "正在连接…"
                    state.isPlaying -> "正在播放 · ${station.category}"
                    else -> "已暂停 · ${station.category}"
                }
                views.setTextViewText(R.id.widget_status, status)
                views.setImageViewResource(
                    R.id.widget_play_pause,
                    if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                )
                // 封面：缓存命中直接用；未命中先用 APP 图标，下载好再刷一次
                val cached = ArtworkLoader.peekMemory(station)
                if (cached != null) {
                    views.setImageViewBitmap(R.id.widget_artwork, cached)
                } else {
                    ArtworkLoader.appIconBitmap(context)?.let {
                        views.setImageViewBitmap(R.id.widget_artwork, it)
                    }
                    ArtworkLoader.load(context, station, maxDim = 256) {
                        updateAll(context)
                    }
                }
            }
            bindClicks(context, views)
            appWidgetManager.updateAppWidget(ids, views)
        }

        private fun pendingBroadcast(context: Context, action: String): PendingIntent {
            val intent = Intent(context, RadioWidgetProvider::class.java).apply { this.action = action }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            return PendingIntent.getBroadcast(context, action.hashCode(), intent, flags)
        }

        private fun pendingOpenApp(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            return PendingIntent.getActivity(context, 0, intent, flags)
        }

        private fun bindClicks(context: Context, views: RemoteViews) {
            views.setOnClickPendingIntent(R.id.widget_open_area, pendingOpenApp(context))
            views.setOnClickPendingIntent(R.id.widget_artwork, pendingOpenApp(context))
            views.setOnClickPendingIntent(R.id.widget_play_pause, pendingBroadcast(context, ACTION_WIDGET_TOGGLE))
            views.setOnClickPendingIntent(R.id.widget_next, pendingBroadcast(context, ACTION_WIDGET_NEXT))
            views.setOnClickPendingIntent(R.id.widget_prev, pendingBroadcast(context, ACTION_WIDGET_PREV))
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_WIDGET_TOGGLE, ACTION_WIDGET_NEXT, ACTION_WIDGET_PREV -> {
                if (PlayerState.state.value.station == null) {
                    // 没在播：打开 APP 让用户选台（进程被杀时 PlayerState 为空也一样）
                    context.startActivity(
                        Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                    )
                    return
                }
                val serviceAction = when (intent.action) {
                    ACTION_WIDGET_TOGGLE -> RadioService.ACTION_TOGGLE
                    ACTION_WIDGET_NEXT -> RadioService.ACTION_NEXT_STATION
                    else -> RadioService.ACTION_PREV_STATION
                }
                val serviceIntent = Intent(context, RadioService::class.java).apply {
                    action = serviceAction
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            }
            ACTION_WIDGET_OPEN -> {
                context.startActivity(
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                )
            }
        }
    }
}
