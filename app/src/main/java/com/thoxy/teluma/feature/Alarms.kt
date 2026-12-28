package com.thoxy.teluma.feature

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.thoxy.teluma.R

/** Alarms of the reminders and of the scheduled recordings, set again after a reboot or an update. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Reminders.scheduleAll(ctx); Recorder.scheduleAll(ctx); Downloads.start(ctx)
                // Settings > General > start on boot
                if (intent.action == Intent.ACTION_BOOT_COMPLETED && com.thoxy.teluma.App.prefs.bootStart) launch(ctx)
            }
            // the user allowed exact alarms: those set without are set again
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> { Reminders.scheduleAll(ctx); Recorder.scheduleAll(ctx) }
            ACTION_REMIND -> Reminders.fire(ctx, intent.getLongExtra("id", 0))
            ACTION_RECORD -> Recorder.fire(ctx, intent.getLongExtra("id", 0))
        }
    }

    companion object {
        const val ACTION_REMIND = "com.thoxy.teluma.REMIND"
        const val ACTION_RECORD = "com.thoxy.teluma.RECORD"

        /**
         * Brings the app to the front from the background (boot, wake-up). Android 10+ only lets it through with the
         * "display over other apps" access, which Settings > General asks for when the option is switched on.
         */
        fun launch(ctx: Context) {
            try { ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } } catch (_: Throwable) {}
        }

        fun set(ctx: Context, action: String, id: Long, at: Long) {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(ctx, (action.hashCode() * 31 + id).toInt(),
                Intent(ctx, AlarmReceiver::class.java).setAction(action).putExtra("id", id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            // the system makes any window last ten minutes at least: a recording is woken before its start and waits for it
            else if (action == ACTION_RECORD) am.setWindow(AlarmManager.RTC_WAKEUP, at - 11 * 60_000, 10 * 60_000, pi)
            else am.setWindow(AlarmManager.RTC_WAKEUP, at - 60_000, 60_000, pi)
        }

        fun cancel(ctx: Context, action: String, id: Long) {
            val pi = PendingIntent.getBroadcast(ctx, (action.hashCode() * 31 + id).toInt(),
                Intent(ctx, AlarmReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE) ?: return
            ctx.getSystemService(AlarmManager::class.java)?.cancel(pi)
        }

        fun notify(ctx: Context, id: Int, title: String, text: String, intent: Intent?) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel("events", ctx.getString(R.string.app_name), NotificationManager.IMPORTANCE_HIGH))
            val b = Notification.Builder(ctx, "events").setSmallIcon(R.drawable.ic_tv).setContentTitle(title).setContentText(text).setAutoCancel(true)
            if (intent != null) b.setContentIntent(PendingIntent.getActivity(ctx, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            try { nm.notify(id, b.build()) } catch (_: SecurityException) {}
        }
    }
}
