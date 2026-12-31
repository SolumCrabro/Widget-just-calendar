package com.solumcrabro.justcalendar

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class CalendarWidgetProvider : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = CalendarGlanceWidget()

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_AUTO_RETURN_TODAY) {
            val pendingResult = goAsync()
            val appContext = context.applicationContext
            scope.launch {
                try {
                    if (NoteStore.resetWidgetDateIfExpired(appContext)) {
                        CalendarGlanceWidget().updateAll(appContext)
                    }
                } catch (_: Throwable) {
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onDisabled(context: Context) {
        cancelAutoReturn(context)
        super.onDisabled(context)
    }

    companion object {
        const val ACTION_AUTO_RETURN_TODAY = "com.solumcrabro.justcalendar.ACTION_WIDGET_AUTO_RETURN"
        private const val AUTO_RETURN_REQUEST_CODE = 0x57494447
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun updateAll(context: Context) {
            val appContext = context.applicationContext
            scope.launch {
                runCatching {
                    CalendarGlanceWidget().updateAll(appContext)
                }
            }
        }

        fun scheduleAutoReturn(context: Context, delayMs: Long) {
            val appContext = context.applicationContext
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pending = autoReturnPendingIntent(appContext, createIfMissing = true) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alarmManager.canScheduleExactAlarms()
            } else {
                true
            }
            runCatching {
                if (canExact) {
                    alarmManager.setExact(AlarmManager.ELAPSED_REALTIME, triggerAt, pending)
                } else {
                    alarmManager.set(AlarmManager.ELAPSED_REALTIME, triggerAt, pending)
                }
            }
        }

        fun cancelAutoReturn(context: Context) {
            val appContext = context.applicationContext
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pending = autoReturnPendingIntent(appContext, createIfMissing = false) ?: return
            alarmManager.cancel(pending)
            pending.cancel()
        }

        private fun autoReturnPendingIntent(context: Context, createIfMissing: Boolean): PendingIntent? {
            val intent = Intent(context, CalendarWidgetProvider::class.java).apply {
                action = ACTION_AUTO_RETURN_TODAY
            }
            val flags = (if (createIfMissing) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE) or
                PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, AUTO_RETURN_REQUEST_CODE, intent, flags)
        }
    }
}
