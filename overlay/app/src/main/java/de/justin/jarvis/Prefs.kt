package de.justin.jarvis

import android.content.Context
import org.json.JSONObject

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    fun geminiKey(c: Context) = sp(c).getString("geminiKey", "")!!.trim()
    fun geminiModel(c: Context) = sp(c).getString("geminiModel", "")!!.trim().ifBlank { "gemini-flash-latest" }
    fun apiKey(c: Context) = sp(c).getString("apiKey", "")!!.trim()
    fun model(c: Context) = sp(c).getString("model", "")!!.trim().ifBlank { "claude-haiku-5-5" }
    fun home(c: Context) = sp(c).getString("home", "")!!.trim()
    fun work(c: Context) = sp(c).getString("work", "")!!.trim()
    fun announce(c: Context) = sp(c).getBoolean("announce", false)

    /** "gemini", "claude" oder "offline" – je nachdem, welcher Schlüssel eingetragen ist. */
    fun mode(c: Context) = when {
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

    /** Übernimmt Werte aus der Oberfläche. Maskierte Schlüssel (••••) bleiben unverändert. */
    fun fromJson(c: Context, j: JSONObject) {
        val e = sp(c).edit()
        fun key(name: String) {
            if (!j.has(name)) return
            val v = j.optString(name).trim()
            if (!v.startsWith("••••")) e.putString(name, v)
        }
        key("geminiKey"); key("apiKey")
        listOf("geminiModel", "model", "home", "work").forEach { if (j.has(it)) e.putString(it, j.optString(it).trim()) }
        if (j.has("announce")) e.putBoolean("announce", j.optBoolean("announce"))
        e.apply()
    }
}
