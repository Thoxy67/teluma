package com.thoxy.teluma.feature

import android.content.Context
import android.content.Intent
import com.thoxy.teluma.App
import com.thoxy.teluma.R
import com.thoxy.teluma.data.Channel
import com.thoxy.teluma.data.Db
import com.thoxy.teluma.data.Program
import com.thoxy.teluma.data.Repo
import com.thoxy.teluma.util.Time

/** Programme reminders: storage and alarms. What a due reminder looks like in the app is up to [presenter]. */
object Reminders {
    /** Set by the activity: shows a due reminder in the app, returns false when the app is not in front. */
    var presenter: ((Db.Reminder) -> Boolean)? = null
    /** the reminder that turned the device on ([wake]), until the app is in front to show it (UI thread) */
    @Volatile var woken: Db.Reminder? = null
    /** run on the UI thread after a reminder is set or removed */
    val listeners = ArrayList<() -> Unit>()
    private fun notifyChanged() = App.main.post { listeners.toList().forEach { it() } }

    /** Sets a reminder for the programme, or removes the one it has; [done] gets the new state on the UI thread. */
    fun toggle(ctx: Context, c: Channel, p: Program, done: (added: Boolean) -> Unit) {
        // the channel's own playlist, not the primary one: another may have a channel of the same key
        val pl = Repo.playlistOf(c) ?: return
        val app = ctx.applicationContext
        App.io.execute {
            val existing = App.db.reminders().firstOrNull { it.pl == pl.id && it.ch == c.key && it.start == p.start }
            if (existing != null) {
                App.db.deleteReminder(existing.id)
                AlarmReceiver.cancel(app, AlarmReceiver.ACTION_REMIND, existing.id)
            } else {
                val id = App.db.addReminder(pl.id, c.key, c.name, p.title, p.start, p.stop)
                AlarmReceiver.set(app, AlarmReceiver.ACTION_REMIND, id, p.start - App.prefs.remindBefore * 60_000L)
            }
            App.main.post { done(existing == null) }
            notifyChanged()
        }
    }

    /** "Watch later": the reminder comes back at the start of the programme, or five minutes later while it is on. */
    fun snooze(ctx: Context, r: Db.Reminder) {
        val app = ctx.applicationContext
        val at = maxOf(r.start, System.currentTimeMillis() + 5 * 60_000L)
        if (at >= r.stop) return
        App.io.execute {
            val id = App.db.addReminder(r.pl, r.ch, r.chName, r.title, r.start, r.stop)
            AlarmReceiver.set(app, AlarmReceiver.ACTION_REMIND, id, at)
        }
    }

    fun delete(ctx: Context, r: Db.Reminder) {
        AlarmReceiver.cancel(ctx.applicationContext, AlarmReceiver.ACTION_REMIND, r.id)
        App.io.execute { App.db.deleteReminder(r.id); notifyChanged() }
    }

    fun all(done: (List<Db.Reminder>) -> Unit) {
        App.io.execute { val l = App.db.reminders(); App.main.post { done(l) } }
    }

    fun has(c: Channel, p: Program, all: List<Db.Reminder>) = all.any { it.ch == c.key && it.pl == Repo.playlistOf(c)?.id && it.start == p.start }

    fun scheduleAll(ctx: Context) {
        App.io.execute {
            val now = System.currentTimeMillis()
            for (r in App.db.reminders()) {
                if (r.stop < now) App.db.deleteReminder(r.id)
                else AlarmReceiver.set(ctx, AlarmReceiver.ACTION_REMIND, r.id, maxOf(now + 1000, r.start - App.prefs.remindBefore * 60_000L))
            }
        }
    }

    fun fire(ctx: Context, id: Long) {
        App.io.execute {
            val r = App.db.reminders().firstOrNull { it.id == id } ?: return@execute
            App.db.deleteReminder(id)
            App.main.post {
                if (App.prefs.reminderWake) wake(ctx)
                if (presenter?.invoke(r) == true) return@post
                // the app is on its way: it shows the reminder itself; the notification stays for when it may not come
                if (App.prefs.reminderWake) woken = r
                AlarmReceiver.notify(ctx, id.toInt(), r.title, r.chName + " · " + Time.hm(r.start),
                    ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.putExtra(EXTRA_CHANNEL, r.ch)?.putExtra(EXTRA_PLAYLIST, r.pl))
            }
        }
    }

    /**
     * Settings > Reminders > Wake up from sleep mode: turns the screen on and brings the app back.
     * Devices decide: a TV in deep standby does not run alarms, and Android 10+ may refuse the start from the background.
     */
    private fun wake(ctx: Context) {
        try {
            val pm = ctx.getSystemService(android.os.PowerManager::class.java)
            @Suppress("DEPRECATION")
            pm?.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "teluma:reminder")?.acquire(10_000)
            ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        } catch (_: Throwable) {}
    }

    /** channel key carried by the notification of a reminder */
    const val EXTRA_CHANNEL = "channel"
    /** id of the channel's playlist, beside it */
    const val EXTRA_PLAYLIST = "playlist"
}
