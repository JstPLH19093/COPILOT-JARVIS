package de.justin.jarvis

import android.content.Context
import org.json.JSONObject

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    fun geminiKey(c: Context) = sp(c).getString("geminiKey", "")!!.trim()
    fun geminiModel(c: Context) = sp(c).getString("geminiModel", "")!!.trim().ifBlank { "gemini-flash-lite-latest" }
    fun apiKey(c: Context) = sp(c).getString("apiKey", "")!!.trim()
    fun model(c: Context) = sp(c).getString("model", "")!!.trim().ifBlank { "claude-haiku-5-5" }
    fun home(c: Context) = sp(c).getString("home", "")!!.trim()
    fun work(c: Context) = sp(c).getString("work", "")!!.trim()
    fun announce(c: Context) = sp(c).getBoolean("announce", false)

    /** KI benutzen (Gemini/Claude) oder alles offline mit festen Befehlen. */
    fun useAi(c: Context) = sp(c).getBoolean("useAi", true)
    /** Sprache für Spracherkennung, Stimme und KI-Antworten, z. B. de-DE oder en-US. */
    fun lang(c: Context) = sp(c).getString("lang", "")!!.trim().ifBlank { "de-DE" }
    /** Name der gewählten Stimme (leer = Standardstimme der Sprache). */
    fun voice(c: Context) = sp(c).getString("voice", "")!!.trim()
    fun rate(c: Context) = sp(c).getFloat("rate", 1.0f).coerceIn(0.5f, 2.0f)
    fun pitch(c: Context) = sp(c).getFloat("pitch", 1.0f).coerceIn(0.5f, 2.0f)

    /** "gemini", "claude" oder "offline" – je nach Schalter und eingetragenem Schlüssel. */
    fun mode(c: Context) = when {
        !useAi(c) -> "offline"
        geminiKey(c).isNotBlank() -> "gemini"
        apiKey(c).isNotBlank() -> "claude"
        else -> "offline"
    }

    fun toJson(c: Context): JSONObject = JSONObject()
        .put("geminiKey", if (geminiKey(c).isNotBlank()) "••••" + geminiKey(c).takeLast(4) else "")
        .put("geminiModel", sp(c).getString("geminiModel", ""))
        .put("apiKey", if (apiKey(c).isNotBlank()) "••••" + apiKey(c).takeLast(4) else "")
        .put("model", sp(c).getString("model", ""))
        .put("home", home(c))
        .put("work", work(c))
        .put("announce", announce(c))
        .put("useAi", useAi(c))
        .put("lang", lang(c))
        .put("voice", voice(c))
        .put("rate", rate(c).toDouble())
        .put("pitch", pitch(c).toDouble())

    /** Übernimmt Werte aus der Oberfläche. Maskierte Schlüssel (••••) bleiben unverändert. */
    fun fromJson(c: Context, j: JSONObject) {
        val e = sp(c).edit()
        fun key(name: String) {
            if (!j.has(name)) return
            val v = j.optString(name).trim()
            if (!v.startsWith("••••")) e.putString(name, v)
        }
        key("geminiKey"); key("apiKey")
        listOf("geminiModel", "model", "home", "work", "lang", "voice").forEach { if (j.has(it)) e.putString(it, j.optString(it).trim()) }
        if (j.has("announce")) e.putBoolean("announce", j.optBoolean("announce"))
        if (j.has("useAi")) e.putBoolean("useAi", j.optBoolean("useAi"))
        if (j.has("rate")) e.putFloat("rate", j.optDouble("rate", 1.0).toFloat())
        if (j.has("pitch")) e.putFloat("pitch", j.optDouble("pitch", 1.0).toFloat())
        e.apply()
    }
}
