package com.pro.radio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Notification tap-to-talk / tap-to-stop (secondary route; whether the
 * action is usable on the lock screen without unlocking depends on the
 * phone's lock-screen notification settings). The foreground service is
 * already running with microphone type, started while the app was visible —
 * that is the condition Android requires for background mic access.
 * Mic opens only between toggle-on and toggle-off, with permit/roger beeps.
 */
class TalkActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val service = RadioService.instance ?: return
        service.toggleTalkFromNotification()
    }
}
