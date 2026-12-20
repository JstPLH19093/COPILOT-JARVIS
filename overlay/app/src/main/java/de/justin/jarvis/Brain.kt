package de.justin.jarvis

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** API-Fehler mit HTTP-Code, damit wir bei Überlastung ausweichen können. */
class ApiException(val code: Int, message: String, val keyError: Boolean = false) : IOException(message)

/**
 * Versteht Befehle: mit Gemini (kostenloser Schlüssel), Claude (optional)
 * oder offline mit festen Sätzen, wenn kein Schlüssel eingetragen ist.
 */
class Brain(private val ctx: Context) {
    companion object {
        private val DIRECT_TOOLS = setOf("navigate", "play_music", "call", "open_app", "set_timer", "set_alarm", "reply_message")
        private const val OFFLINE_HELP = "Im Offline-Modus verstehe ich nur feste Befehle, zum Beispiel:"
        private val WHATSAPP = Regex("\\s*(?:per|über|auf|via|bei)\\s+whats\\s?app", RegexOption.IGNORE_CASE)
        private val SMS = Regex("\\s*(?:per|über|als|via)\\s+sms", RegexOption.IGNORE_CASE)
        private val DICTATE = Regex("^(?:jarvis\\s+)?(?:(?:eine |ne |neue )?(?:nachricht|whatsapp|sms) (?:schreiben|diktieren|senden|schicken)|schreib\\w* (?:eine |ne )?(?:neue )?(?:nachricht|whatsapp|sms)|ich (?:will|möchte|muss) (?:eine |ne )?(?:nachricht|whatsapp|sms) (?:schreiben|schicken|senden|diktieren))(?:\\s+(?:per|über) (?:whatsapp|sms))?$")
    }

    private var history = JSONArray()
    private var historyMode = ""
    private var last = 0L
    private var pending: String? = null
    private var draft: Pair<String, String>? = null   // Offline: (Kontakt, Text) wartet auf „ja“
    private var lastChat: String? = null              // Offline: zuletzt vorgelesener Chat
    private var awaitText = false                     // Offline: nächster Satz ist der Antworttext
    private var awaitWho = false                      // „Nachricht schreiben“: nächster Satz ist der Empfänger
    private var via = ""                              // "whatsapp" wenn ausdrücklich gewünscht
    private val actions = Actions(ctx)

    fun setPending(s: String) { pending = s }
    fun clearPending() { pending = null }
    /** „Stopp“: offene Entwürfe und Gesprächsverlauf verwerfen. */
    fun reset() { draft = null; awaitText = false; awaitWho = false; via = ""; lastChat = null; history = JSONArray() }
    /** Merkt sich den zuletzt angesagten Chat, damit „Ja“ → Antwort klappt. */
    fun rememberChat(title: String) { lastChat = title; draft = null; awaitText = false; awaitWho = false }

    /**
     * Beim Start im Hintergrund: Verbindung zur KI schon aufbauen (TLS-Handshake dauert
     * über Handy-Hotspot oft eine halbe Sekunde und mehr) und die App-Liste einlesen.
     */
    fun warmUp() {
        try { Actions.appList(ctx) } catch (_: Exception) {}
        val url = when (Prefs.mode(ctx)) {
            "gemini" -> "https://generativelanguage.googleapis.com/"
            "claude" -> "https://api.anthropic.com/"
            else -> return
        }
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 5_000; c.readTimeout = 5_000
            val code = c.responseCode
            (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() }
            Log.i(JarvisService.TAG, "warmup: Verbindung vorbereitet")
        } catch (e: Exception) { Log.i(JarvisService.TAG, "warmup: ${e.message}") }
    }

    fun handle(text: String): String {
        val mode = Prefs.mode(ctx)
        if (mode != historyMode || System.currentTimeMillis() - last > 3 * 60_000 || history.length() > 24) {
            history = JSONArray(); historyMode = mode
        }
        last = System.currentTimeMillis()
        val userText = pending?.let { "[$it]\n$text" } ?: text
        pending = null
        // Licht, Fernseher, Szenen: immer lokal und sofort – auch ohne Internet.
        // Nicht, während gerade eine Nachricht diktiert wird („Schreib Lynn: mach das Licht aus“).
        if (!awaitText && !awaitWho && draft == null &&
            !Regex("^(?:jarvis\\s+)?(?:antworte|antwort|schreib|schick|sende|sag)", RegexOption.IGNORE_CASE).containsMatchIn(text.trim())) {
            try { Home.handle(ctx, text)?.let { return it } } catch (e: Exception) { Log.w(JarvisService.TAG, "home: ${e.message}") }
        }
        if (mode == "offline") return offline(text)

        // Nachrichten schicken geht ohne Internet-Umweg: schnell und auch bei schlechtem Netz.
        localReply(text, strict = true)?.let { return it }
        // Feste Befehle (Uhrzeit, Timer, Navigation, Musik, Anrufen …) sofort erledigen – ohne auf die KI zu warten.
        if (!userText.startsWith("[")) {
            offline(text, looseReply = false).takeUnless { it.startsWith(OFFLINE_HELP) }?.let {
                Log.i(JarvisService.TAG, "brain: schnell ohne KI")
                return it
            }
        }

        return try {
            if (mode == "gemini") gemini(userText) else claude(userText)
        } catch (e: Exception) {
            history = JSONArray()
            val overloaded = e is ApiException && !e.keyError
            if (overloaded || e is java.net.SocketTimeoutException || e is java.net.UnknownHostException ||
                e is java.net.ConnectException || (e.message ?: "").contains("timeout", true)) {
                val local = offline(text)
                if (!local.startsWith(OFFLINE_HELP)) local
                else if (overloaded) "Die KI hat gerade ein Problem, versuch es gleich nochmal. Einfache Befehle wie Antworte Lynn oder Navigiere nach Hause gehen trotzdem."
                else "Ich erreiche die KI gerade nicht, das Internet ist zu langsam. Einfache Befehle wie Antworte Lynn oder Navigiere nach Hause gehen trotzdem."
            } else throw e
        }
    }

    // ---------------- Gemini ----------------

    private fun gemini(userText: String): String {
        history.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText))))
        repeat(6) {
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system()))))
                .put("contents", history)
                .put("tools", Actions.geminiDefs)
                .put("generationConfig", JSONObject().put("maxOutputTokens", 250))
            val r = geminiCall(body)
            val content = r.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                ?: return "Gemini hat keine Antwort geliefert, versuch es nochmal."
            if (!content.has("role")) content.put("role", "model")
            history.put(content)
            val parts = content.optJSONArray("parts") ?: JSONArray()
            val responses = JSONArray()
            val text = StringBuilder()
            val results = mutableListOf<String>()
            var onlyActions = true
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                val call = p.optJSONObject("functionCall")
                if (call != null) {
                    val name = call.optString("name")
                    val out = actions.run(name, call.optJSONObject("args") ?: JSONObject())
                    results.add(out)
                    if (name !in DIRECT_TOOLS || out.startsWith("Fehler") || out.endsWith("?")) onlyActions = false
                    responses.put(JSONObject().put("functionResponse",
                        JSONObject().put("name", name).put("response", JSONObject().put("result", out))))
                } else if (p.has("text") && !p.optBoolean("thought")) {
                    text.append(p.optString("text")).append(' ')
                }
            }
            if (responses.length() == 0) return clean(text.toString())
            history.put(JSONObject().put("role", "user").put("parts", responses))
            // Bei reinen Aktionen (Navigation, Musik, Timer …) ist das Ergebnis schon die Antwort:
            // keine zweite Runde zur KI, das spart mehrere Sekunden.
            if (onlyActions) {
                history.put(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", results.joinToString(" ")))))
                return clean(results.joinToString(" "))
            }
        }
        history = JSONArray()
        return "Das hat zu lange gedauert, versuch es bitte nochmal."
    }

    /** Probiert bei Überlastung (503/500/429) oder unbekanntem Modell automatisch andere Gemini-Modelle. */
    private fun geminiCall(body: JSONObject): JSONObject {
        val models = listOf(Prefs.geminiModel(ctx), "gemini-flash-lite-latest", "gemini-2.5-flash-lite", "gemini-2.5-flash", "gemini-flash-latest").distinct()
        var lastError: Exception? = null
        val started = System.currentTimeMillis()
        for ((i, model) in models.withIndex()) {
            // Kein langes „Nachdenken“ der KI: im Auto zählt schnelle Antwort
            val b = JSONObject(body.toString())
            if (!model.contains("pro")) b.getJSONObject("generationConfig")
                .put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            try {
                val t0 = System.currentTimeMillis()
                val r = try {
                    post("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent",
                        mapOf("x-goog-api-key" to Prefs.geminiKey(ctx)), b, "Gemini", model)
                } catch (e: ApiException) {
                    // Modell kennt die Denk-Einstellung nicht → ohne sie nochmal
                    if (e.code == 400 && (e.message ?: "").contains("thinking", true)) post(
                        "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent",
                        mapOf("x-goog-api-key" to Prefs.geminiKey(ctx)), body, "Gemini", model)
                    else throw e
                }
                Log.i(JarvisService.TAG, "gemini: $model in ${System.currentTimeMillis() - t0} ms")
                return r
            } catch (e: ApiException) {
                if (e.keyError) throw e
                lastError = e
                // Nicht ewig andere Modelle probieren – lieber schnell offline antworten
                if (System.currentTimeMillis() - started > 8_000) break
            }
        }
        throw lastError ?: IOException("Gemini nicht erreichbar")
    }

    // ---------------- Claude ----------------

    private fun claude(userText: String): String {
        history.put(JSONObject().put("role", "user").put("content", userText))
        repeat(6) {
            val model = Prefs.model(ctx)
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", 400)
                .put("system", system())
                .put("tools", Actions.defs)
                .put("messages", history)
            val r = post(
                "https://api.anthropic.com/v1/messages",
                mapOf("x-api-key" to Prefs.apiKey(ctx), "anthropic-version" to "2023-06-01"), body, "Claude", model
            )
            val content = r.getJSONArray("content")
            history.put(JSONObject().put("role", "assistant").put("content", content))
            if (r.optString("stop_reason") != "tool_use") {
                val sb = StringBuilder()
                for (i in 0 until content.length()) {
                    val b = content.getJSONObject(i)
                    if (b.optString("type") == "text") sb.append(b.optString("text")).append(' ')
                }
                return clean(sb.toString())
            }
            val results = JSONArray()
            for (i in 0 until content.length()) {
                val b = content.getJSONObject(i)
                if (b.optString("type") == "tool_use") {
                    val out = actions.run(b.getString("name"), b.optJSONObject("input") ?: JSONObject())
                    results.put(JSONObject().put("type", "tool_result").put("tool_use_id", b.getString("id")).put("content", out))
                }
            }
            history.put(JSONObject().put("role", "user").put("content", results))
        }
        history = JSONArray()
        return "Das hat zu lange gedauert, versuch es bitte nochmal."
    }

    // ---------------- Offline (ohne Schlüssel) ----------------

    private fun offline(raw: String, looseReply: Boolean = true): String {
        val t = raw.trim().trimEnd('.', '!', '?')
        val s = t.lowercase(Locale.GERMAN)
        fun a(name: String, vararg kv: Pair<String, String>) =
            actions.run(name, JSONObject().apply { kv.forEach { put(it.first, it.second) } })

        if (looseReply) localReply(raw, strict = false)?.let { return it }
        if (Regex("^(nein|nö|ne|nee|abbrechen|danke|passt schon)$").matches(s)) return "Okay."
        if (Regex("nachricht|geschrieben|vorlesen|lies").containsMatchIn(s)) {
            MessageListener.refresh(ctx)
            val list = MessageStore.all()
            if (list.isEmpty()) return actions.noMessages()
            val who = Regex("(?:von|hat)\\s+(\\p{L}+)").find(s)?.groupValues?.get(1)
            val c = who?.let { MessageStore.find(it) } ?: list.first()
            draft = null
            lastChat = c.title
            val said = c.lines.filter { it.isNotBlank() && !it.startsWith("Ich: ") }.takeLast(3)
                .joinToString(" ") { l -> l.trim().let { if (it.last() in ".!?") it else "$it." } }
            return "${c.title} schreibt: $said Willst du antworten?"
        }
        var m = Regex("(?:navigier\\w*|fahr\\w*|route|bring mich)\\s+(?:mich\\s+)?(?:nach|zu[rm]?|zur|in die|ins)?\\s*(.+)").find(s)
        if (m != null) return a("navigate", "destination" to m.groupValues[1].replace(Regex("^hause$"), "zuhause"))
        m = Regex("(?:spiel\\w*|musik von|hör\\w*)\\s+(?:musik\\s+)?(?:von\\s+)?(.*)").find(s)
        if (m != null || s == "musik") return a("play_music", "query" to (m?.groupValues?.get(1) ?: ""))
        m = Regex("ruf\\w*\\s+(.+?)\\s+an").find(s) ?: Regex("(?:anrufen|telefonier\\w*)\\s+(?:mit\\s+)?(.+)").find(s)
        if (m != null) return a("call", "name" to m.groupValues[1])
        m = Regex("timer\\D*(\\d+[.,]?\\d*)\\s*(sek|min|std|stunde)?").find(s)
        if (m != null) {
            val n = m.groupValues[1].replace(",", ".").toDouble()
            val unit = m.groupValues[2]
            val min = when { unit.startsWith("sek") -> n / 60; unit.startsWith("st") -> n * 60; else -> n }
            return a("set_timer", "minutes" to min.toString(), "label" to "Timer")
        }
        m = Regex("(?:weck\\w*|wecker)\\D*(\\d{1,2}(?:[:.]\\d{2})?)").find(s)
        if (m != null) return a("set_alarm", "time" to m.groupValues[1], "label" to "Wecker")
        if (Regex("termin|kalender|heute an|morgen an").containsMatchIn(s))
            return a("get_calendar", "days" to if (s.contains("woche")) "7" else if (s.contains("morgen")) "2" else "1")
        m = Regex("(?:öffne|öffnen|starte die app|geh (?:in|auf) die)\\s+(?:die |das |den )?(.+?)(?:\\s+app)?$").find(s)
        if (m != null) return a("open_app", "name" to m.groupValues[1])
        if (Regex("uhr|wie spät").containsMatchIn(s)) return "Es ist " + SimpleDateFormat("HH:mm", Locale.GERMAN).format(Date()) + " Uhr."
        return OFFLINE_HELP + " Nachricht schreiben. Antworte Lynn, bin gleich da. Navigiere nach Hause. Öffne WhatsApp. Licht an. Fernseher lauter. Für freie Sätze trag einen kostenlosen Gemini-Schlüssel ein."
    }

    /**
     * Antworten auf Chats ohne KI: „Antworte Lynn: …“ → „Senden?“ → „Ja“.
     * strict = true: nur übernehmen, wenn der Chat wirklich bekannt ist (sonst darf die KI ran).
     */
    private fun localReply(raw: String, strict: Boolean): String? {
        val t = raw.trim().trimEnd('.', '!', '?')
        val s = t.lowercase(Locale.GERMAN)
        val no = Regex("^(nein|nö|ne|abbrechen|stopp|lass)")
        // Beim Empfänger und beim Nachrichtentext nur abbrechen, wenn NUR das Abbruchwort kommt –
        // sonst wurden Nachrichten wie „Lass uns essen“ oder „Neue Idee …“ verworfen.
        val onlyNo = Regex("^(nein|nö|ne|nee|abbrechen|stopp|lass|lass mal|lass es|vergiss es)$")
        val yes = Regex("^(ja|jo|jep|jawohl|passt|senden|sende|schick|abschicken|okay|ok|genau)\\b")

        if (awaitWho) {
            awaitWho = false
            if (onlyNo.matches(s)) return "Okay."
            val name = t.removePrefix("an ").removePrefix("An ").trim()
            via = if (WHATSAPP.containsMatchIn(name)) "whatsapp" else via
            val clean = name.replace(WHATSAPP, "").replace(SMS, "").trim()
            val who = MessageStore.find(clean)?.title ?: actions.contactName(clean)
            if (who == null) {
                awaitWho = true
                return "$clean finde ich weder in deinen Chats noch in den Kontakten. An wen?"
            }
            lastChat = who; draft = null; awaitText = true
            return "Was soll ich $who schreiben?"
        }
        if (awaitText && lastChat != null) {
            awaitText = false
            if (onlyNo.matches(s)) return "Okay."
            val msg = emojis(t)
            draft = lastChat!! to msg
            return "Ich schicke an $lastChat: $msg. Senden?"
        }
        // „Nachricht schreiben“ / „Ich will eine Nachricht schicken“ → An wen? → Text → Senden?
        if (DICTATE.matches(s)) {
            draft = null; awaitText = false; lastChat = null; awaitWho = true
            via = if (WHATSAPP.containsMatchIn(s)) "whatsapp" else ""
            return "An wen?"
        }
        // „Schreib Lynn eine Nachricht“ (ohne Text) → Was soll ich schreiben?
        Regex("^(?:schreib\\w*|schick\\w*|sende?)\\s+(?:an\\s+)?(.+?)\\s+(?:eine |ne )?(?:nachricht|whatsapp|sms)(?:\\s+(?:per|über|auf) (?:whatsapp|sms))?$").find(s)?.let { mm ->
            val name = mm.groupValues[1].replace(WHATSAPP, "").replace(SMS, "").trim()
            val who = MessageStore.find(name)?.title ?: actions.contactName(name) ?: name
            via = if (WHATSAPP.containsMatchIn(s)) "whatsapp" else ""
            lastChat = who; draft = null; awaitText = true
            return "Was soll ich $who schreiben?"
        }
        if (lastChat != null && draft == null && Regex("^(ja|jo|jep|okay|ok)$").matches(s)) {
            awaitText = true
            return "Was soll ich $lastChat schreiben?"
        }
        draft?.let { (who, msg) ->
            draft = null
            lastChat = null
            if (yes.containsMatchIn(s)) {
                val ch = via; via = ""
                return actions.run("reply_message", JSONObject().put("contact", who).put("text", msg).put("via", ch))
            }
            if (no.containsMatchIn(s)) return "Okay, nicht gesendet."
        }
        val m = Regex("^(?:antworte|antwort an|antworte an|schreib|schreibe|sag|schick|schicke|sende)\\s+(.+?)\\s*[:,]?\\s+(?:dass\\s+)?(.+)$", RegexOption.IGNORE_CASE).find(t)
            ?: return null
        if (s.startsWith("sag mir")) return null
        val viaWa = WHATSAPP.containsMatchIn(t)
        val whoRaw = m.groupValues[1].removePrefix("an ").replace(WHATSAPP, "").replace(SMS, "")
            .removeSuffix(" eine nachricht").removeSuffix(" ne nachricht").trim()
        val chat = MessageStore.find(whoRaw)
        // Ohne offenen Chat: im Telefonbuch suchen (dann geht es per SMS bzw. WhatsApp)
        val contact = if (chat == null) actions.contactName(whoRaw) else null
        if (strict && chat == null && contact == null) return null
        val who = chat?.title ?: contact ?: whoRaw
        via = if (viaWa) "whatsapp" else ""
        val msg = emojis(m.groupValues[2]
            .replace(Regex("^\\s*(?:per|über|auf|via)\\s+(?:whats\\s?app|sms)\\s*[:,]?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^(eine |ne )?nachricht\\s*[:,]?\\s*(dass\\s+)?", RegexOption.IGNORE_CASE), ""))
        if (msg.isBlank()) return null
        draft = who to msg
        return "Ich schicke an $who: $msg. Senden?"
    }

    private fun emojis(text: String): String {
        var t = text
        val map = listOf(
            "herz emoji" to "❤️", "herz-emoji" to "❤️", "herzchen" to "❤️", "kuss emoji" to "😘", "kuss-emoji" to "😘",
            "lachender smiley" to "😂", "lach emoji" to "😂", "lach-emoji" to "😂", "daumen hoch" to "👍",
            "smiley" to "😊", "zwinker smiley" to "😉", "trauriger smiley" to "😢",
        )
        map.forEach { (k, v) -> t = t.replace(Regex("[,\\s]*(mit\\s+)?(einem\\s+)?" + Regex.escape(k), RegexOption.IGNORE_CASE), " $v") }
        return t.trim()
    }

    // ---------------- Gemeinsames ----------------

    private fun clean(s: String) = s.replace(Regex("[*#_`]"), "").trim().ifBlank { "Erledigt." }

    private fun system(): String {
        val now = SimpleDateFormat("EEEE, d. MMMM yyyy, HH:mm", Locale.GERMAN).format(Date())
        val home = Prefs.home(ctx).ifBlank { "nicht eingetragen" }
        val work = Prefs.work(ctx).ifBlank { "nicht eingetragen" }
        val language = Locale.forLanguageTag(Prefs.lang(ctx)).getDisplayLanguage(Locale.GERMAN).ifBlank { "Deutsch" }
        return """
Du bist Jarvis, der Sprachassistent von Justin auf seinem Android-Handy. Meist fährt er dabei Auto (Renault Clio mit Android Auto).
Alles, was du schreibst, wird laut vorgelesen: Antworte auf $language, locker und kurz (höchstens zwei Sätze), ohne Markdown, ohne Listen und ohne Emojis in deiner eigenen Antwort.

Du kannst mit Werkzeugen Nachrichten vorlesen und beantworten (WhatsApp, SMS, Telegram usw.), navigieren, Musik auf Spotify starten, Kontakte anrufen, Apps öffnen, Termine aus dem Kalender lesen sowie Timer und Wecker stellen. Nutze sie direkt, statt nur darüber zu reden.

Nachrichten vorlesen: Rufe get_messages auf und lies die passenden Nachrichten natürlich vor („Lynn schreibt: …“).
Nachrichten beantworten: Schreib den Text so, wie Justin ihn sagt, in seinem Ton. Emojis setzt du als echte Zeichen ein, wenn er sie nennt (Herz → ❤️, Kuss → 😘, lachender Smiley → 😂, Daumen hoch → 👍, Smiley → 😊) oder wenn er „mit Emoji“ sagt.
Bevor du reply_message aufrufst, sag kurz, was du schickst, und frag „Senden?“. Erst wenn er zustimmt (ja, passt, schick, senden …), rufst du reply_message auf. Sagt er direkt „sofort senden“, sendest du ohne Rückfrage. Will er etwas ändern, passe den Text an und frag erneut.
Auch neue Nachrichten an Kontakte ohne offenen Chat gehen mit reply_message: freihändig per SMS. Will er ausdrücklich WhatsApp (via=whatsapp) und es gibt keinen offenen Chat, öffnet sich WhatsApp nur mit fertigem Text und er muss selbst auf Senden tippen – sag das und weise darauf hin, das erst im Stand zu tun.
Systemeinstellungen wie WLAN, Bluetooth, Ton, Akku oder Standort öffnest du mit open_app.

Wenn deine Antwort mit einer Frage endet, hört das Handy danach automatisch zu. Stelle deshalb nur Rückfragen, wenn du wirklich eine Antwort brauchst.
Du hast keine Live-Daten zu Wetter, Verkehr oder Blitzern; sag das ehrlich, wenn danach gefragt wird.
Sicherheit geht vor: Ermutige ihn nie, während der Fahrt aufs Handy zu schauen oder zu tippen.

Jetzt: $now. Zuhause: $home. Arbeit: $work.
""".trim()
    }

    private fun post(url: String, headers: Map<String, String>, body: JSONObject, who: String, model: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 6_000
        c.readTimeout = 15_000
        c.setRequestProperty("content-type", "application/json")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        // Kein disconnect(): so bleibt die Verbindung offen und die nächste Anfrage spart den Verbindungsaufbau
        val txt = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code == 401 || code == 403 || (code == 400 && txt.contains("API key", true)))
            throw ApiException(code, "Der $who-Schlüssel stimmt nicht.", keyError = true)
        if (code == 404) throw ApiException(code, "Das Modell $model gibt es nicht. Lass das Modellfeld leer oder trag ein anderes ein.")
        if (code == 429) throw ApiException(code, "Zu viele Anfragen, kurz warten.")
        if (code == 503 || code == 500 || code == 502 || code == 504) throw ApiException(code, "$who ist gerade überlastet.")
        if (code >= 400) throw ApiException(code, "$who-Fehler $code: ${txt.take(160)}")
        return JSONObject(txt)
    }
}
