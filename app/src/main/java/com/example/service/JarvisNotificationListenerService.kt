package com.example.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CapturedNotification(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postedAt: Long
)

/**
 * Optional user-enabled NotificationListenerService capturing active notifications in memory
 * so JARVIS can summarize unread messages only when the user explicitly asks.
 */
class JarvisNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        refreshActive()
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        refreshActive()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        refreshActive()
    }

    private fun refreshActive() {
        val list = runCatching {
            activeNotifications.orEmpty()
                .filter { !it.isOngoing }
                .mapNotNull { sbn ->
                    val extras = sbn.notification.extras
                    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
                    val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
                    if (title.isEmpty() && text.isEmpty()) null
                    else CapturedNotification(
                        key = sbn.key,
                        packageName = sbn.packageName,
                        title = title,
                        text = text,
                        postedAt = sbn.postTime
                    )
                }
                .sortedByDescending { it.postedAt }
                .take(30)
        }.getOrDefault(emptyList())
        _notifications.value = list
    }

    companion object {
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _notifications = MutableStateFlow<List<CapturedNotification>>(emptyList())
        val notifications: StateFlow<List<CapturedNotification>> = _notifications.asStateFlow()

        fun isEnabledInSettings(context: Context): Boolean {
            val flat = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            val expected = ComponentName(context, JarvisNotificationListenerService::class.java).flattenToString()
            return flat.split(':').any { it.equals(expected, ignoreCase = true) } || _isConnected.value
        }
    }
}
