package de.justin.jarvis

import androidx.core.app.NotificationCompat

class Conv(
    val key: String,
    val app: String,
    var title: String,
    val lines: MutableList<String>,
    var action: NotificationCompat.Action?,
    var time: Long,
)

/** Merkt sich die letzten Chats, aus denen Nachrichten kamen – inklusive Antwort-Knopf. */
object MessageStore {
    private val convs = LinkedHashMap<String, Conv>()

    /** Wird bei jeder neuen Nachricht aufgerufen (vom Hintergrunddienst gesetzt). */
    @Volatile
    var listener: ((Conv) -> Unit)? = null

    val APPS = mapOf(
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "org.telegram.messenger" to "Telegram",
        "org.thoughtcrime.securesms" to "Signal",
        "com.samsung.android.messaging" to "SMS",
        "com.google.android.apps.messaging" to "SMS",
        "com.facebook.orca" to "Messenger",
        "com.instagram.android" to "Instagram",
        "com.snapchat.android" to "Snapchat",
    ) + (if (BuildConfig.DEBUG) mapOf(BuildConfig.APPLICATION_ID to "TestChat") else emptyMap())

    /**
     * Neue oder schon vorhandene Benachrichtigung übernehmen.
     * [notify] = false beim Einlesen alter Benachrichtigungen (keine Ansage).
     */
    fun put(pkg: String, rawTitle: String, newLines: List<String>, action: NotificationCompat.Action?,
            time: Long = System.currentTimeMillis(), notify: Boolean = true) {
        val title = rawTitle.replace(Regex("\\s*\\(\\d+ [^)]*\\)$"), "").trim()
        if (title.isBlank()) return
        val key = "$pkg|${title.lowercase()}"
        var conv: Conv
        var changed: Boolean
        synchronized(this) {
            val c = convs[key]
            if (c == null) {
                conv = Conv(key, APPS[pkg] ?: pkg, title, newLines.takeLast(8).toMutableList(), action, time)
                convs[key] = conv
                changed = true
            } else {
                conv = c
                if (action != null) conv.action = action
                val fresh = newLines.filter { it !in conv.lines }
                fresh.forEach { conv.lines.add(it) }
                while (conv.lines.size > 8) conv.lines.removeAt(0)
                changed = fresh.isNotEmpty()
                if (changed) conv.time = maxOf(conv.time, time)
            }
            if (convs.size > 25) {
                convs.values.minByOrNull { it.time }?.let { convs.remove(it.key) }
            }
        }
        if (notify && changed) listener?.invoke(conv)
    }

    @Synchronized
    fun all(): List<Conv> = convs.values.sortedByDescending { it.time }

    /** Name vereinfachen, damit „Lin“, „Linn“ und „Lynn ❤️“ zusammenpassen. */
    fun norm(s: String): String = s.lowercase()
        .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss")
        .replace(Regex("[^a-z ]"), " ")
        .replace("ph", "f").replace("th", "t").replace("ck", "k").replace("ie", "i")
        .replace('y', 'i').replace(Regex("h(?=[^aeiou]|$)"), "")
        .replace(Regex("(.)\\1+"), "$1")
        .replace(Regex("\\s+"), " ").trim()

    private fun dist(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) {
                val tmp = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return d[b.length]
    }

    @Synchronized
    fun find(query: String): Conv? {
        val q = query.lowercase().trim()
        val list = convs.values.sortedByDescending { it.time }
        if (q.isBlank()) return list.firstOrNull()
        list.firstOrNull { it.title.lowercase() == q }?.let { return it }
        list.firstOrNull { it.title.lowercase().contains(q) }?.let { return it }
        list.firstOrNull { q.contains(it.title.lowercase()) }?.let { return it }
        // Ähnlich klingende Namen (Spracherkennung schreibt Namen oft anders)
        val nq = norm(q)
        if (nq.isBlank()) return null
        val qWords = nq.split(" ").filter { it.length >= 2 }
        return list.firstOrNull { c ->
            val words = norm(c.title).split(" ").filter { it.length >= 2 }
            words.any { w -> qWords.any { qw -> w == qw || (qw.length >= 4 && w.length >= 4 && dist(w, qw) <= 1) } }
        }
    }
}
