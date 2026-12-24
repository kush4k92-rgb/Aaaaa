package com.example.service

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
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
    val postedAt: Long,
    val canReply: Boolean = false
)

/**
 * Optional user-enabled NotificationListenerService capturing active notifications in memory
 * so JARVIS can summarize unread messages and reply via RemoteInput only when explicitly asked.
 */
class JarvisNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        _isConnected.value = true
        refreshActive()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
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
        val actionsMap = LinkedHashMap<String, Notification.Action>()
        val list = runCatching {
            activeNotifications.orEmpty()
                .filter { !it.isOngoing }
                .mapNotNull { sbn ->
                    val extras = sbn.notification.extras
                    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
                    val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
                    val replyAction = sbn.notification.actions?.firstOrNull { act ->
                        act.remoteInputs?.isNotEmpty() == true
                    }
                    if (replyAction != null) {
                        actionsMap[sbn.key] = replyAction
                    }
                    if (title.isEmpty() && text.isEmpty()) null
                    else CapturedNotification(
                        key = sbn.key,
                        packageName = sbn.packageName,
                        title = title,
                        text = text,
                        postedAt = sbn.postTime,
                        canReply = replyAction != null
                    )
                }
                .sortedByDescending { it.postedAt }
                .take(30)
        }.getOrDefault(emptyList())
        replyActions.clear()
        replyActions.putAll(actionsMap)
        _notifications.value = list
    }

    fun replyToNotification(key: String, replyText: String): Boolean {
        val action = replyActions[key] ?: return false
        val remoteInputs = action.remoteInputs ?: return false
        val intent = Intent()
        val bundle = Bundle()
        remoteInputs.forEach { ri ->
            bundle.putCharSequence(ri.resultKey, replyText)
        }
        RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
        return runCatching {
            action.actionIntent.send(this, 0, intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        @Volatile
        var instance: JarvisNotificationListenerService? = null
            private set

        private val replyActions = LinkedHashMap<String, Notification.Action>()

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
