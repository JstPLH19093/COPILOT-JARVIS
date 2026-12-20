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
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Zeigt die Holo-Oberfläche (assets/ui/index.html) im Vollbild und verbindet sie mit dem Dienst. */
class MainActivity : Activity() {

    companion object {
        /** Schnellaktion aus Kachel oder App-Kürzel: "talk" oder "dictate". */
        const val EXTRA_QUICK = "quick"
        @Volatile private var calCache: JSONArray = JSONArray()
        @Volatile private var calAt = 0L
    }

    private lateinit var web: WebView
    @Volatile private var downloading = false
    @Volatile private var downloadText = ""
    @Volatile private var homeReply = ""
    @Volatile private var homeBusy = false
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#050B14")
        window.navigationBarColor = Color.parseColor("#050B14")
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#050B14"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(), "Jarvis")
        setContentView(web)
        web.loadUrl("file:///android_asset/ui/index.html")
        tts = TextToSpeech(this) { ok -> ttsReady = ok == TextToSpeech.SUCCESS }
        fullscreen()
        handleQuick(intent)
        handleTestIntent(intent)
        setupShortcuts()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleQuick(intent)
        handleTestIntent(intent)
    }

    /** Kachel / langes Drücken aufs App-Symbol: sofort sprechen oder Nachricht diktieren. */
    private fun handleQuick(i: Intent?) {
        if (i == null) return
        val q = i.getStringExtra(EXTRA_QUICK) ?: return
        i.removeExtra(EXTRA_QUICK)
        if (!has(Manifest.permission.RECORD_AUDIO)) { askPermissions(); return }
        when (q) {
            "talk" -> startJarvis(svc().setAction(JarvisService.ACTION_TALK))
            "dictate" -> startJarvis(svc().setAction(JarvisService.ACTION_TEXT).putExtra(JarvisService.EXTRA_TEXT, "Nachricht schreiben"))
        }
    }

    /** Startet den Dienst direkt mit dem Befehl – ohne feste Wartezeit. */
    private fun startJarvis(i: Intent) {
        if (JarvisService.running) startService(i) else startForegroundService(i)
    }

    /** App-Kürzel beim langen Drücken auf das Jarvis-Symbol. */
    private fun setupShortcuts() {
        try {
            val sm = getSystemService(android.content.pm.ShortcutManager::class.java) ?: return
            fun sc(id: String, label: String, q: String) = android.content.pm.ShortcutInfo.Builder(this, id)
                .setShortLabel(label)
                .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_mic))
                .setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(EXTRA_QUICK, q))
                .build()
            sm.dynamicShortcuts = listOf(sc("talk", "Sprechen", "talk"), sc("dictate", "Nachricht diktieren", "dictate"))
        } catch (e: Exception) { Log.e(JarvisService.TAG, "shortcuts", e) }
    }

    /** Nur in Test-Builds: Befehle über adb schicken (automatischer Emulator-Test). */
    private fun handleTestIntent(i: Intent?) {
        if (!BuildConfig.DEBUG || i == null) return
        val cmd = i.getStringExtra("cmd") ?: return
        Log.i(JarvisService.TAG, "test-cmd: $cmd")
        val svc = Intent(this, JarvisService::class.java)
        when {
            cmd == "__model" -> Thread {
                try { ModelFiles.download(this) { }; Log.i(JarvisService.TAG, "test-model: geladen") }
                catch (e: Exception) { Log.e(JarvisService.TAG, "test-model: Fehler ${e.message}") }
            }.start()
            cmd == "__fakemsg" -> fakeMessage()
            cmd == "__voices" -> Log.i(JarvisService.TAG, "test-voices de-DE: " + Bridge().voices("de-DE"))
            cmd.startsWith("__settings ") -> {
                // Format: key=wert;key=wert (z. B. lang=en-US;rate=1.5;pitch=0.8;useAi=false)
                val j = JSONObject()
                cmd.removePrefix("__settings ").split(";").map { it.split("=", limit = 2) }.filter { it.size == 2 }.forEach { (k, v) ->
                    when (k.trim()) {
                        "rate", "pitch" -> j.put(k.trim(), v.trim().toDouble())
                        "useAi", "announce" -> j.put(k.trim(), v.trim().toBoolean())
                        else -> j.put(k.trim(), v.trim())
                    }
                }
                Prefs.fromJson(this, j)
                Log.i(JarvisService.TAG, "test-settings: " + Prefs.toJson(this))
                if (JarvisService.running) startService(Intent(this, JarvisService::class.java).setAction(JarvisService.ACTION_SETTINGS))
            }
            else -> testCommand(cmd, svc)
        }
    }

    private fun testCommand(cmd: String, svc: Intent) {
        when (cmd) {
            "start" -> startForegroundService(svc)
            "talk" -> startService(svc.setAction(JarvisService.ACTION_TALK))
            "stop" -> startService(svc.setAction(JarvisService.ACTION_STOP))
            else -> startService(svc.setAction(JarvisService.ACTION_TEXT).putExtra(JarvisService.EXTRA_TEXT, cmd))
        }
    }

    /** Test: echte Chat-Benachrichtigung mit Antwort-Knopf posten, wie WhatsApp es tut. */
    private fun fakeMessage() {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel("testchat", "Testchat", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val pi = android.app.PendingIntent.getBroadcast(this, 7, Intent(this, TestReplyReceiver::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
        val input = androidx.core.app.RemoteInput.Builder("reply").setLabel("Antworten").build()
        val action = androidx.core.app.NotificationCompat.Action.Builder(0, "Antworten", pi).addRemoteInput(input).build()
        val me = androidx.core.app.Person.Builder().setName("Ich").build()
        val lynn = androidx.core.app.Person.Builder().setName("Lynn ❤️").build()
        val style = androidx.core.app.NotificationCompat.MessagingStyle(me)
            .addMessage("Kommst du heute?", System.currentTimeMillis(), lynn)
        val n = androidx.core.app.NotificationCompat.Builder(this, "testchat")
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle("Lynn ❤️").setContentText("Kommst du heute?")
            .setStyle(style)
            .extend(androidx.core.app.NotificationCompat.WearableExtender().addAction(action))
            .build()
        nm.notify(77, n)
        Log.i(JarvisService.TAG, "test-fakemsg: gepostet")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            fullscreen()
            // Für den Test: prüfen, ob Status- und Navigationsleiste wirklich weg sind
            web.postDelayed({
                try {
                    val ins = window.decorView.rootWindowInsets
                    if (Build.VERSION.SDK_INT >= 30 && ins != null) Log.i(JarvisService.TAG,
                        "fullscreen: statusBar=${ins.isVisible(WindowInsets.Type.statusBars())} navBar=${ins.isVisible(WindowInsets.Type.navigationBars())}")
                } catch (_: Exception) {}
            }, 800)
        }
    }

    /** Statusleiste und Navigationsleiste ausblenden – Wischen vom Rand holt sie kurz zurück. */
    private fun fullscreen() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false)
                window.insetsController?.let {
                    it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
            }
        } catch (e: Exception) { Log.e(JarvisService.TAG, "fullscreen", e) }
    }

    override fun onResume() {
        super.onResume()
        fullscreen()
        web.evaluateJavascript("window.refresh && refresh()", null)
    }

    override fun onDestroy() {
        try { tts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val list = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CALENDAR,
        )
        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(list.toTypedArray(), 1)
    }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    private fun svc() = Intent(this, JarvisService::class.java)

    inner class Bridge {

        @JavascriptInterface
        fun state(): String {
            val c = this@MainActivity
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val checks = JSONObject()
                .put("mic", has(Manifest.permission.RECORD_AUDIO))
                .put("contacts", has(Manifest.permission.READ_CONTACTS) && has(Manifest.permission.CALL_PHONE))
                .put("sms", has(Manifest.permission.SEND_SMS))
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
            // Kalender nur jede Minute neu lesen statt jede Sekunde – entlastet die Oberfläche
            if (now - calAt > 60_000) {
                val cal = JSONArray()
                try { Actions(c).calendarItems(7).forEach { cal.put(JSONObject().put("time", it.first).put("text", it.second)) } } catch (_: Exception) {}
                calCache = cal; calAt = now
            }
            val cal = calCache
            return JSONObject()
                .put("running", JarvisService.running)
                .put("status", JarvisService.status)
                .put("phase", if (JarvisService.running) JarvisService.phase else "off")
                .put("mode", Prefs.mode(c))
                .put("hasKey", Prefs.geminiKey(c).isNotBlank() || Prefs.apiKey(c).isNotBlank())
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

        /** Verfügbare Stimmen für eine Sprache (z. B. de-DE). */
        @JavascriptInterface
        fun voices(lang: String): String {
            val out = JSONArray()
            val t = tts ?: return out.toString()
            if (!ttsReady) return out.toString()
            try {
                val want = Locale.forLanguageTag(lang)
                t.voices?.filter { it.locale.language == want.language && (want.country.isBlank() || it.locale.country == want.country) }
                    ?.filter { !it.isNetworkConnectionRequired || it.features?.contains("notInstalled") != true }
                    ?.sortedWith(compareBy<android.speech.tts.Voice>({ it.isNetworkConnectionRequired }, { it.name }))
                    ?.forEach { v ->
                        out.put(JSONObject().put("name", v.name)
                            .put("label", v.name.substringAfter('#').ifBlank { v.name }.replace('_', ' ')
                                + (if (v.isNetworkConnectionRequired) " (online)" else "")))
                    }
            } catch (e: Exception) { Log.e(JarvisService.TAG, "voices", e) }
            return out.toString()
        }

        /** Probe hören mit den aktuell gewählten (noch nicht gespeicherten) Werten. */
        @JavascriptInterface
        fun preview(lang: String, voice: String, rate: Double, pitch: Double) {
            val t = tts ?: return
            if (!ttsReady) { toast("Sprachausgabe startet noch …"); return }
            try {
                val loc = Locale.forLanguageTag(lang)
                t.language = loc
                if (voice.isNotBlank()) t.voices?.firstOrNull { it.name == voice }?.let { t.voice = it }
                t.setSpeechRate(rate.toFloat())
                t.setPitch(pitch.toFloat())
                val text = if (loc.language == "de") "Hallo Justin, so klinge ich jetzt." else "Hello Justin, this is how I sound now."
                t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "preview")
            } catch (e: Exception) { toast("Diese Stimme geht gerade nicht") }
        }

        @JavascriptInterface
        fun toggle() = runOnUiThread {
            if (JarvisService.running) {
                startService(svc().setAction(JarvisService.ACTION_STOP))
            } else {
                if (!has(Manifest.permission.RECORD_AUDIO)) { toast("Bitte zuerst das Mikrofon erlauben"); askPermissions() }
                else startForegroundService(svc())
            }
        }

        @JavascriptInterface
        fun talk() = runOnUiThread {
            if (!has(Manifest.permission.RECORD_AUDIO)) { toast("Bitte zuerst das Mikrofon erlauben"); askPermissions(); return@runOnUiThread }
            startJarvis(svc().setAction(JarvisService.ACTION_TALK))
        }

        @JavascriptInterface
        fun send(text: String) = runOnUiThread {
            if (text.isBlank()) return@runOnUiThread
            val i = svc().setAction(JarvisService.ACTION_TEXT).putExtra(JarvisService.EXTRA_TEXT, text)
            if (!JarvisService.running && !has(Manifest.permission.RECORD_AUDIO)) { toast("Bitte zuerst das Mikrofon erlauben"); askPermissions(); return@runOnUiThread }
            startJarvis(i)
        }

        /** Schnellstart-Knöpfe: App oder Systembereich direkt öffnen, ohne Sprachausgabe. */
        @JavascriptInterface
        fun launch(name: String) {
            Thread {
                val r = Actions(this@MainActivity).run("open_app", JSONObject().put("name", name))
                if (!r.contains("geöffnet")) toast(r)
            }.start()
        }

        @JavascriptInterface
        fun save(json: String) {
            try {
                Prefs.fromJson(this@MainActivity, JSONObject(json))
                if (JarvisService.running) runOnUiThread { startService(svc().setAction(JarvisService.ACTION_SETTINGS)) }
                toast("Gespeichert")
            } catch (e: Exception) { toast("Fehler beim Speichern") }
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
                    "ttsdata" -> startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
                }
            } catch (e: Exception) { toast("Konnte die Einstellung nicht öffnen") }
        }

        // ---------- Zuhause (Licht & Fernseher) ----------
        @JavascriptInterface
        fun home(): String = Home.state(this@MainActivity).put("reply", homeReply).put("busy", homeBusy).toString()

        private fun homeRun(block: () -> String) {
            homeBusy = true
            Thread {
                homeReply = try { block() } catch (e: Exception) { e.message ?: "Fehler" }
                homeBusy = false
            }.start()
        }

        @JavascriptInterface
        fun homeLight(json: String) = homeRun { Home.lightAction(this@MainActivity, JSONObject(json)) }

        @JavascriptInterface
        fun homeTv(json: String) = homeRun { Home.tvAction(this@MainActivity, JSONObject(json)) }

        @JavascriptInterface
        fun homeScene(name: String) = homeRun { Home.scene(this@MainActivity, name) }

        @JavascriptInterface
        fun homeDiscover() = homeRun {
            val n = Home.discover(this@MainActivity)
            if (n > 0) "$n Lampe(n) gefunden." else "Keine Lampen gefunden. Gleiches WLAN? In der WiZ-App „Lokale Kommunikation“ an?"
        }

        @JavascriptInterface
        fun homeSave(json: String) {
            try { Home.saveSettings(this@MainActivity, JSONObject(json)); toast("Gespeichert") } catch (e: Exception) { toast("Fehler beim Speichern") }
        }

        @JavascriptInterface
        fun homePair(ip: String) = homeRun {
            Home.saveSettings(this@MainActivity, JSONObject().put("tvIp", ip.trim()))
            val r = Home.tvAction(this@MainActivity, JSONObject().put("op", "key").put("key", "KEY_INFO"))
            if (r == "Erledigt.") { Home.tvPower(this@MainActivity); "Fernseher verbunden ✓" } else r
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
