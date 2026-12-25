package com.itachi.android.hands

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.itachi.android.ItachiApp

/**
 * Innovation #1b: Reschedules all pending ITACHI reminders after device reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        runCatching {
            val app = context.applicationContext as? ItachiApp ?: return
            for (rem in app.container.reminders.pending()) {
                ReminderReceiver.schedule(context, rem)
            }
        }
    }
}
