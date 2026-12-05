package de.justin.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject

/** Zeigt die Holo-Oberfläche (assets/ui/index.html) und verbindet sie mit dem Dienst. */
class MainActivity : Activity() {

    private lateinit var web: WebView
    @Volatile private var downloading = false
    @Volatile private var downloadText = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#050B14")
        window.navigationBarColor = Color.parseColor("#050B14")
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#050B14"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(), "Jarvis")
        setContentView(web)
        web.loadUrl("file:///android_asset/ui/index.html")
    }

    override fun onResume() {
        super.onResume()
        web.evaluateJavascript("window.refresh && refresh()", null)
    }

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val list = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CALENDAR,
        )
        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(list.toTypedArray(), 1)
    }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    inner class Bridge {

        @JavascriptInterface
        fun state(): String {
            val c = this@MainActivity
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val checks = JSONObject()
                .put("mic", has(Manifest.permission.RECORD_AUDIO))
                .put("contacts", has(Manifest.permission.READ_CONTACTS) && has(Manifest.permission.CALL_PHONE))
                .put("calendar", has(Manifest.permission.READ_CALENDAR))
                .put("notif", NotificationManagerCompat.getEnabledListenerPackages(c).contains(packageName))
                .put("overlay", Settings.canDrawOverlays(c))
                .put("battery", pm.isIgnoringBatteryOptimizations(packageName))
                .put("model", ModelFiles.dir(c) != null)
            val log = JSONArray()
            synchronized(JarvisService.log) {
                JarvisService.log.takeLast(30).forEach {
                    log.put(JSONObject().put("who", it.first).put("text", it.second).put("time", it.third))
                }
            }
            val now = System.currentTimeMillis()
            val chats = JSONArray()
            MessageStore.all().take(12).forEach {
                chats.put(JSONObject().put("app", it.app).put("title", it.title)
                    .put("last", it.lines.lastOrNull() ?: "").put("min", (now - it.time) / 60000)
                    .put("count", it.lines.count { l -> !l.startsWith("Ich: ") }))
            }
            val cal = JSONArray()
            try { Actions(c).calendarItems(7).forEach { cal.put(JSONObject().put("time", it.first).put("text", it.second)) } } catch (_: Exception) {}
            return JSONObject()
                .put("running", JarvisService.running)
                .put("status", JarvisService.status)
                .put("phase", if (JarvisService.running) JarvisService.phase else "off")
                .put("mode", Prefs.mode(c))
                .put("commands", JarvisService.commandsToday)
                .put("checks", checks)
                .put("settings", Prefs.toJson(c))
                .put("log", log)
                .put("chats", chats)
                .put("calendar", cal)
                .put("downloading", downloading)
                .put("downloadText", downloadText)
                .toString()
        }

        @JavascriptInterface
        fun toggle() = runOnUiThread {
            if (JarvisService.running) {
                startService(Intent(this@MainActivity, JarvisService::class.java).setAction(JarvisService.ACTION_STOP))
            } else {
                if (!has(Manifest.permission.RECORD_AUDIO)) { toast("Bitte zuerst das Mikrofon erlauben"); askPermissions() }
                else startForegroundService(Intent(this@MainActivity, JarvisService::class.java))
            }
        }

        @JavascriptInterface
        fun talk() = runOnUiThread {
            if (!JarvisService.running) {
                if (!has(Manifest.permission.RECORD_AUDIO)) { askPermissions(); return@runOnUiThread }
                startForegroundService(Intent(this@MainActivity, JarvisService::class.java))
                web.postDelayed({
                    startService(Intent(this@MainActivity, JarvisService::class.java).setAction(JarvisService.ACTION_TALK))
                }, 1500)
            } else {
                startService(Intent(this@MainActivity, JarvisService::class.java).setAction(JarvisService.ACTION_TALK))
            }
        }

        @JavascriptInterface
        fun send(text: String) = runOnUiThread {
            if (text.isBlank()) return@runOnUiThread
            val i = Intent(this@MainActivity, JarvisService::class.java)
                .setAction(JarvisService.ACTION_TEXT).putExtra(JarvisService.EXTRA_TEXT, text)
            if (!JarvisService.running) {
                if (!has(Manifest.permission.RECORD_AUDIO)) { toast("Bitte zuerst das Mikrofon erlauben"); askPermissions(); return@runOnUiThread }
                startForegroundService(Intent(this@MainActivity, JarvisService::class.java))
                web.postDelayed({ startService(i) }, 1500)
            } else startService(i)
        }

        @JavascriptInterface
        fun save(json: String) {
            try { Prefs.fromJson(this@MainActivity, JSONObject(json)); toast("Gespeichert") } catch (e: Exception) { toast("Fehler beim Speichern") }
        }

        @JavascriptInterface
        fun open(what: String) = runOnUiThread {
            try {
                when (what) {
                    "perms" -> askPermissions()
                    "notif" -> { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); toast("„Jarvis Nachrichten“ einschalten") }
                    "overlay" -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    "battery" -> try {
                        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    } catch (e: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    "aistudio" -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/app/apikey")))
                }
            } catch (e: Exception) { toast("Konnte die Einstellung nicht öffnen") }
        }

        @JavascriptInterface
        fun downloadModel() {
            if (downloading) return
            downloading = true
            downloadText = "Starte Download …"
            Thread {
                downloadText = try {
                    ModelFiles.download(this@MainActivity) { p -> downloadText = p }
                    if (JarvisService.running) "Weckwort bereit – Jarvis einmal neu starten" else "Weckwort bereit ✓"
                } catch (e: Exception) {
                    "Download fehlgeschlagen: ${e.message}"
                }
                downloading = false
            }.start()
        }
    }
}
