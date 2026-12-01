package com.example.locall.voice.agent.follow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private const val TAG = "BootReceiver"

/**
 * Re-arms task reminders after a device reboot (or app upgrade). AlarmManager alarms do NOT survive a
 * reboot, and the app otherwise only re-arms them from [com.example.locall.MainActivity] on launch —
 * so a scheduled reminder would silently never fire until the user next opened the app. This receiver
 * closes that gap by calling [FollowUpManager.rescheduleAll] as soon as the system comes back up.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        // onReceive runs on the main thread and can't suspend; goAsync() keeps the process alive for
        // the short DB read + alarm re-arm, and we finish() the token when done.
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                FollowUpManager.rescheduleAll(appContext)
                Log.i(TAG, "re-armed reminders after $action")
            } catch (t: Throwable) {
                Log.w(TAG, "reminder reschedule after boot failed", t)
            } finally {
                pending.finish()
            }
        }
    }
}
