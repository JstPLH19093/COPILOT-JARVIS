package de.justin.jarvis

import android.Manifest
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Alles, was Jarvis auf dem Handy tun kann. Claude ruft diese Werkzeuge auf. */
class Actions(private val ctx: Context) {

    fun run(name: String, i: JSONObject): String = try {
        when (name) {
            "get_messages" -> messages()
            "reply_message" -> reply(i.optString("contact"), i.optString("text"))
            "navigate" -> navigate(i.optString("destination"))
            "play_music" -> music(i.optString("query"))
            "call" -> call(i.optString("name"))
            "open_app" -> openApp(i.optString("name"))
            "get_calendar" -> calendar(i.optString("days").toIntOrNull() ?: 1)
            "set_timer" -> timer(i.optString("minutes"), i.optString("label"))
            "set_alarm" -> alarm(i.optString("time"), i.optString("label"))
            else -> "Unbekanntes Werkzeug: $name"
        }
    } catch (e: Exception) {
        "Fehler: ${e.javaClass.simpleName} ${e.message ?: ""}"
    }

    private fun messages(): String {
        MessageListener.refresh(ctx)
        val list = MessageStore.all().take(8)
        if (list.isEmpty()) return noMessages()
        val now = System.currentTimeMillis()
        return list.joinToString("\n") { c ->
            val min = (now - c.time) / 60000
            "${c.app} | ${c.title} | vor $min Min. | " + c.lines.joinToString(" / ")
        }
    }

    private fun reply(contact: String, text: String): String {
        if (text.isBlank()) return "Kein Text angegeben."
        if (!MessageListener.allowed(ctx)) return noAccess()
        MessageListener.refresh(ctx)
        val c = MessageStore.find(contact)
            ?: return "Ich finde keinen Chat mit $contact. Ich kann nur auf Chats antworten, von denen gerade eine Benachrichtigung da ist oder seit dem Start von Jarvis eine kam."
        val action = c.action ?: return "${c.title} kann ich in ${c.app} nicht direkt antworten, die App bietet dafür keinen Antwort-Knopf."
        val inputs = action.remoteInputs ?: return "Diese App erlaubt keine direkte Antwort."
        val intent = Intent()
        val results = Bundle()
        inputs.forEach { results.putCharSequence(it.resultKey, text) }
        RemoteInput.addResultsToIntent(inputs, intent, results)
        try {
            action.actionIntent?.send(ctx, 0, intent) ?: return "Der Antwort-Knopf von ${c.title} ist abgelaufen. Warte auf die nächste Nachricht."
        } catch (e: android.app.PendingIntent.CanceledException) {
            c.action = null
            return "Der Antwort-Knopf von ${c.title} ist abgelaufen, wahrscheinlich hast du den Chat schon auf dem Handy geöffnet. Bei der nächsten Nachricht geht es wieder."
        }
        c.lines.add("Ich: $text")
        return "Gesendet an ${c.title} (${c.app})."
    }

    fun noAccess() = "Ich habe keinen Zugriff auf deine Benachrichtigungen. Öffne die Jarvis-App, geh auf Setup und schalte Jarvis Nachrichten ein."

    fun noMessages() = if (!MessageListener.allowed(ctx)) noAccess() else "Gerade sind keine ungelesenen Chat-Nachrichten da."

    private fun place(d: String): String {
        val s = d.trim().lowercase()
        if (s in listOf("zuhause", "zu hause", "nach hause", "home", "heim")) return Prefs.home(ctx).ifBlank { d }
        if (s in listOf("arbeit", "zur arbeit", "büro", "work")) return Prefs.work(ctx).ifBlank { d }
        return d
    }

    private fun navigate(dest: String): String {
        val key = dest.trim().lowercase()
        if (key in listOf("zuhause", "zu hause", "nach hause", "home", "heim") && Prefs.home(ctx).isBlank())
            return "Deine Adresse für Zuhause fehlt noch. Trag sie in der Jarvis-App unter Setup ein."
        if (key in listOf("arbeit", "zur arbeit", "büro", "work") && Prefs.work(ctx).isBlank())
            return "Deine Adresse für die Arbeit fehlt noch. Trag sie in der Jarvis-App unter Setup ein."
        val d = place(dest)
        if (d.isBlank()) return "Kein Ziel angegeben."
        try {
            start(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(d)))
                .setPackage("com.google.android.apps.maps"))
        } catch (e: ActivityNotFoundException) {
            start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(d))))
        }
        return "Navigation nach $d gestartet." + overlayHint()
    }

    private fun music(q: String): String {
        val query = q.ifBlank { "meine Lieblingssongs" }
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY, query)
        try {
            start(Intent(i).setPackage("com.spotify.music"))
        } catch (e: ActivityNotFoundException) {
            start(i)
        }
        return "Musik gestartet: $query." + overlayHint()
    }

    private fun call(name: String): String {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return "Mir fehlt die Berechtigung für Kontakte."
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED)
            return "Mir fehlt die Berechtigung für Anrufe."
        var found: Pair<String, String>? = null
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%${name.trim()}%"),
            null
        )?.use { cur ->
            if (cur.moveToFirst()) found = cur.getString(0) to cur.getString(1)
        }
        val (who, number) = found ?: return "Keinen Kontakt „$name“ gefunden."
        start(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number))))
        return "Rufe $who an."
    }

    private fun openApp(name: String): String {
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
        val hit = apps.firstOrNull { it.loadLabel(pm).toString().equals(name, true) }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().contains(name, true) }
            ?: return "App „$name“ nicht gefunden."
        val launch = pm.getLaunchIntentForPackage(hit.activityInfo.packageName)
            ?: return "App „$name“ lässt sich nicht öffnen."
        start(launch)
        return "${hit.loadLabel(pm)} geöffnet." + overlayHint()
    }

    fun calendarItems(days: Int): List<Pair<Long, String>> {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val from = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }.timeInMillis
        val to = from + days.coerceIn(1, 14) * 86_400_000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
        android.content.ContentUris.appendId(uri, from)
        android.content.ContentUris.appendId(uri, to)
        val out = mutableListOf<Pair<Long, String>>()
        ctx.contentResolver.query(
            uri.build(),
            arrayOf(CalendarContract.Instances.BEGIN, CalendarContract.Instances.TITLE, CalendarContract.Instances.ALL_DAY),
            null, null, "${CalendarContract.Instances.BEGIN} ASC"
        )?.use { c ->
            val f = SimpleDateFormat("EEE dd.MM. HH:mm", Locale.GERMAN)
            val d = SimpleDateFormat("EEE dd.MM.", Locale.GERMAN)
            while (c.moveToNext() && out.size < 30) {
                val begin = c.getLong(0)
                val title = c.getString(1) ?: "(ohne Titel)"
                val allDay = c.getInt(2) == 1
                out.add(begin to ((if (allDay) d.format(Date(begin)) + " ganztägig" else f.format(Date(begin))) + " – " + title))
            }
        }
        return out
    }

    private fun calendar(days: Int): String {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED)
            return "Mir fehlt die Berechtigung für den Kalender."
        val list = calendarItems(days)
        return if (list.isEmpty()) "Keine Termine in diesem Zeitraum." else list.joinToString("\n") { it.second }
    }

    private fun timer(minutes: String, label: String): String {
        val m = minutes.replace(",", ".").toDoubleOrNull() ?: return "Wie viele Minuten?"
        val sec = (m * 60).toInt().coerceIn(1, 24 * 3600)
        start(Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, sec)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Jarvis" })
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true))
        val dauer = when {
            sec == 60 -> "1 Minute"
            sec % 60 == 0 -> "${sec / 60} Minuten"
            else -> "$sec Sekunden"
        }
        return "Timer auf $dauer gestellt."
    }

    private fun alarm(time: String, label: String): String {
        val m = Regex("(\\d{1,2})[:.]?(\\d{2})?").find(time) ?: return "Welche Uhrzeit?"
        val h = m.groupValues[1].toInt().coerceIn(0, 23)
        val min = m.groupValues[2].ifBlank { "0" }.toInt().coerceIn(0, 59)
        start(Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h)
            .putExtra(AlarmClock.EXTRA_MINUTES, min)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Jarvis" })
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true))
        return "Wecker auf %d:%02d Uhr gestellt.".format(h, min)
    }

    private fun start(i: Intent) {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun overlayHint() =
        if (Settings.canDrawOverlays(ctx)) ""
        else " Hinweis: Ohne die Berechtigung „Über anderen Apps anzeigen“ kann Android das Öffnen im Hintergrund blockieren."

    companion object {
        class Spec(val name: String, val desc: String, val props: List<Pair<String, String>>)

        val specs = listOf(
            Spec("get_messages", "Liefert die zuletzt eingegangenen Chats (App, Chat/Absender, Alter, letzte Nachrichten), neueste zuerst.", emptyList()),
            Spec("reply_message", "Sendet eine Antwort in einen Chat, aus dem kürzlich eine Nachricht kam (WhatsApp, SMS, Telegram …).",
                listOf("contact" to "Name des Chats oder Absenders, z. B. Lynn", "text" to "Fertiger Nachrichtentext, Emojis als echte Zeichen")),
            Spec("navigate", "Startet Google-Maps-Navigation. Für Zuhause/Arbeit einfach 'zuhause' bzw. 'arbeit' angeben.",
                listOf("destination" to "Adresse, Ort oder Name, z. B. 'Lidl Wilkau-Haßlau'")),
            Spec("play_music", "Spielt Musik auf Spotify ab.", listOf("query" to "Künstler, Song, Album, Playlist oder Stimmung")),
            Spec("call", "Ruft einen Kontakt aus dem Telefonbuch an.", listOf("name" to "Name des Kontakts")),
            Spec("open_app", "Öffnet eine installierte App.", listOf("name" to "Name der App, z. B. 'YouTube'")),
            Spec("get_calendar", "Liest Termine aus dem Handy-Kalender ab heute.", listOf("days" to "Anzahl Tage ab heute, z. B. '1' für heute, '7' für die Woche")),
            Spec("set_timer", "Stellt einen Timer.", listOf("minutes" to "Dauer in Minuten, z. B. '10' oder '0.5'", "label" to "Kurzer Name, z. B. 'Pizza'")),
            Spec("set_alarm", "Stellt einen Wecker.", listOf("time" to "Uhrzeit im Format HH:MM, z. B. '06:30'", "label" to "Kurzer Name")),
        )

        private fun schema(s: Spec, lowerType: Boolean): JSONObject {
            val p = JSONObject()
            s.props.forEach { (k, d) -> p.put(k, JSONObject().put("type", if (lowerType) "string" else "STRING").put("description", d)) }
            return JSONObject().put("type", if (lowerType) "object" else "OBJECT").put("properties", p)
                .put("required", JSONArray(s.props.map { it.first }))
        }

        /** Werkzeuge im Format der Claude-API. */
        val defs: JSONArray
            get() = JSONArray().apply {
                specs.forEach { put(JSONObject().put("name", it.name).put("description", it.desc).put("input_schema", schema(it, true))) }
            }

        /** Werkzeuge im Format der Gemini-API. */
        val geminiDefs: JSONArray
            get() = JSONArray().put(JSONObject().put("functionDeclarations", JSONArray().apply {
                specs.forEach { s ->
                    val f = JSONObject().put("name", s.name).put("description", s.desc)
                    if (s.props.isNotEmpty()) f.put("parameters", schema(s, false))
                    put(f)
                }
            }))
    }
}
