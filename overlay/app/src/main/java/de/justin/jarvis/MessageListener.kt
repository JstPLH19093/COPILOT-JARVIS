package de.justin.jarvis

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** Liest Chat-Benachrichtigungen mit und merkt sich den Antwort-Knopf. */
class MessageListener : NotificationListenerService() {

    companion object {
        @Volatile private var instance: MessageListener? = null

        /** Hat der Nutzer „Jarvis Nachrichten“ in den Einstellungen erlaubt? */
        fun allowed(c: Context) = NotificationManagerCompat.getEnabledListenerPackages(c).contains(c.packageName)

        /** Alle gerade sichtbaren Chat-Benachrichtigungen (auch ältere) neu einlesen. */
        fun refresh(c: Context) {
            val l = instance
            if (l == null) {
                if (allowed(c)) try { NotificationListenerService.requestRebind(ComponentName(c, MessageListener::class.java)) } catch (_: Exception) {}
                return
            }
            l.scan()
        }

        /** Antwort-Knopf finden – auch den versteckten für Smartwatches (WhatsApp auf Samsung). */
        fun replyAction(n: Notification): NotificationCompat.Action? {
            fun ok(a: NotificationCompat.Action?) = a != null && a.remoteInputs?.any { it.allowFreeFormInput } == true
            for (i in 0 until NotificationCompat.getActionCount(n)) {
                val a = NotificationCompat.getAction(n, i)
                if (ok(a)) return a
            }
            return NotificationCompat.WearableExtender(n).actions.firstOrNull { ok(it) }
        }
    }

    override fun onListenerConnected() {
        instance = this
        Log.i(JarvisService.TAG, "messages: Zugriff aktiv")
        scan()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        try { NotificationListenerService.requestRebind(ComponentName(this, MessageListener::class.java)) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun scan() {
        try {
            activeNotifications?.forEach { handle(it, notify = false) }
        } catch (e: Exception) { Log.e(JarvisService.TAG, "scan", e) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = handle(sbn, notify = true)

    private fun handle(sbn: StatusBarNotification, notify: Boolean) {
        try {
            val pkg = sbn.packageName
            if (pkg !in MessageStore.APPS) return
            val n = sbn.notification ?: return
            val reply = replyAction(n)
            if (pkg == packageName && reply == null) return  // eigene Jarvis-Benachrichtigung
            // Zusammenfassungen ohne Antwort-Knopf („5 Nachrichten aus 2 Chats“) überspringen
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0 && reply == null) return

            val ex = n.extras
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
            val title = (style?.conversationTitle
                ?: ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
                ?: ex.getCharSequence(Notification.EXTRA_TITLE))?.toString() ?: return

            val lines = style?.messages
                ?.filter { it.text != null && it.person != null }
                ?.takeLast(5)
                ?.map { m ->
                    val who = m.person?.name?.toString().orEmpty()
                    if (style.isGroupConversation && who.isNotBlank()) "$who: ${m.text}" else m.text.toString()
                }
                ?.takeIf { it.isNotEmpty() }
                ?: listOfNotNull((ex.getCharSequence(Notification.EXTRA_BIG_TEXT)
                    ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString())

            if (lines.isEmpty()) return
            MessageStore.put(pkg, title, lines, reply, if (notify) System.currentTimeMillis() else sbn.postTime, notify)
            Log.i(JarvisService.TAG, "messages: ${MessageStore.APPS[pkg]} „$title“ (${if (reply != null) "mit" else "ohne"} Antwort-Knopf)")
        } catch (e: Exception) {
            Log.e(JarvisService.TAG, "notification", e)
        }
    }
}
