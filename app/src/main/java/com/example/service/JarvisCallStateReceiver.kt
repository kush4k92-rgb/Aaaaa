package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.example.JarvisApp

/**
 * Forwards system PHONE_STATE broadcasts into AiCallAssistantManager for Speakerphone AI Call Mode.
 */
class JarvisCallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val app = context.applicationContext as? JarvisApp ?: return
        app.callAssistantManager.onTelephonyStateChanged(stateStr)
    }
}
