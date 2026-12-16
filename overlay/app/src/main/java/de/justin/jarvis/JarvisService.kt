package de.justin.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import java.util.Locale
import java.util.concurrent.Executors
import org.vosk.android.RecognitionListener as VoskListener

/**
 * Läuft im Hintergrund: hört auf „Jarvis“, nimmt dann den Befehl auf,
 * versteht ihn (KI oder offline) und spricht die Antwort.
 * „Stopp“ bricht jederzeit ab, auch während Jarvis spricht.
 */
class JarvisService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_TALK = "de.justin.jarvis.TALK"
        const val ACTION_STOP = "de.justin.jarvis.STOP"
        const val ACTION_TEXT = "de.justin.jarvis.TEXT"
        const val ACTION_SETTINGS = "de.justin.jarvis.SETTINGS"
        const val EXTRA_TEXT = "text"
        private const val CHANNEL = "jarvis"
        private const val NOTIF_ID = 1
        const val TAG = "JarvisTest"

        @Volatile var running = false
        @Volatile var status = "Aus"
        @Volatile var onStatus: ((String) -> Unit)? = null
        @Volatile var phase = "off"   // off, wake, listen, think, speak

        /** Gesprächsverlauf für die Oberfläche: (wer, Text, Zeit). */
        val log = mutableListOf<Triple<String, String, Long>>()
        var commandsToday = 0
        private var commandsDay = -1

        fun addLog(who: String, text: String) = synchronized(log) {
            Log.i(TAG, "$who: $text")
            log.add(Triple(who, text, System.currentTimeMillis()))
            while (log.size > 40) log.removeAt(0)
            if (who == "du") {
                val day = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_YEAR)
                if (day != commandsDay) { commandsDay = day; commandsToday = 0 }
                commandsToday++
            }
        }

        /** Nur die aktuelle Aktion abbrechen, Jarvis bleibt an. */
        private val CANCEL_WORDS = Regex("^(halt|abbrechen|abbruch|ruhe|sei still|schon gut|vergiss es|nichts|cancel|never mind)$")
        /** Jarvis komplett beenden – dazu gehört auch „Stopp“. */
        private val QUIT_WORDS = Regex("^(jarvis )?(stopp?|beenden|beende dich|ausschalten|schalte dich aus|aus|tschüss|tschüs|bis später|shut down|quit)$")
    }

    private enum class S { OFF, WAKE, COMMAND, THINK, SPEAK }

    private var state = S.OFF
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private var model: Model? = null
    private var vosk: SpeechService? = null
    private var rec: Recognizer? = null
    private var sr: SpeechRecognizer? = null
    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private lateinit var brain: Brain
    private lateinit var am: AudioManager
    private var focus: AudioFocusRequest? = null
    private var tone: ToneGenerator? = null
    private var thinkId = 0
    /** Stimme muss neu eingestellt werden (nur nach Änderungen – spart bei jeder Antwort Zeit). */
    private var voiceDirty = true
    /** Antwort, die kam, bevor die Sprachausgabe bereit war. */
    private var pendingSay: Triple<String, Boolean, Boolean>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        am = getSystemService(AUDIO_SERVICE) as AudioManager
        brain = Brain(this)
        createChannel()
        try {
            val n = buildNotification("Startet …")
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground fehlgeschlagen", e)
            status = "Konnte nicht starten: Mikrofon-Berechtigung fehlt?"
            onStatus?.invoke(status)
            stopSelf()
            return
        }
        running = true
        phase = "wake"
        tts = TextToSpeech(this, this)
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (_: Exception) { null }
        MessageStore.listener = { c -> main.post { announce(c) } }
        setStatus("Bereit – tippe auf den Kern oder sag „Jarvis“")
        // Verbindung zur KI und App-Liste schon vorbereiten, damit der erste Befehl schnell geht
        Thread { brain.warmUp() }.start()
        exec.execute {
            val dir = ModelFiles.dir(this)
            if (dir != null) {
                try { model = Model(dir.absolutePath); Log.i(TAG, "Weckwort geladen") } catch (e: Exception) { Log.e(TAG, "Modell", e); model = null }
            }
            main.post { if (running && (state == S.OFF || state == S.WAKE)) startWake() }
        }
        state = S.WAKE
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_TALK -> main.post { talkNow() }
            ACTION_SETTINGS -> main.post { voiceDirty = true; applyVoice() }
            ACTION_TEXT -> intent.getStringExtra(EXTRA_TEXT)?.let { t ->
                main.post {
                    interrupt()
                    handleText(t)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        state = S.OFF
        main.removeCallbacksAndMessages(null)
        MessageStore.listener = null
        stopVosk()
        try { sr?.destroy() } catch (_: Exception) {}
        sr = null
        if (::tts.isInitialized) { try { tts.stop(); tts.shutdown() } catch (_: Exception) {} }
        tone?.release()
        releaseFocus()
        exec.execute { try { model?.close() } catch (_: Exception) {} }
        exec.shutdown()
        status = "Aus"
        phase = "off"
        Log.i(TAG, "Dienst beendet")
        onStatus?.invoke(status)
        super.onDestroy()
    }

    /** „Stopp“ / „Jarvis beenden“: sofort still sein und den Dienst beenden. */
    private fun quit() {
        interrupt()
        brain.reset()
        Log.i(TAG, "quit: Jarvis wird beendet")
        addLog("jarvis", "Jarvis beendet.")
        stopSelf()
    }

    /** Sprechen-Knopf: bricht alles ab und hört sofort zu. */
    private fun talkNow() {
        interrupt()
        beep()
        main.postDelayed({ startCommand(0) }, 250)
    }

    /** Stoppt Sprechen, Zuhören und Weckwort – ohne den Dienst zu beenden. */
    private fun interrupt() {
        main.removeCallbacksAndMessages(null)
        thinkId++
        pendingSay = null
        stopVosk()
        if (::tts.isInitialized) { try { tts.stop() } catch (_: Exception) {} }
        sr?.let { finish(it) }
    }

    // ---------- Offline-Erkennung mit Vosk: Weckwort „Jarvis“ und „Stop“ während Jarvis spricht ----------

    private val voskListener = object : VoskListener {
        // Zwischenergebnisse nur fürs Weckwort – beim Sprechen zählen nur fertig erkannte Wörter
        override fun onPartialResult(hypothesis: String?) { if (state == S.WAKE) heard(hypothesis, false) }
        override fun onResult(hypothesis: String?) = heard(hypothesis, true)
        override fun onFinalResult(hypothesis: String?) {}
        override fun onError(exception: Exception?) { Log.e(TAG, "Vosk", exception) }
        override fun onTimeout() {}
    }

    private fun heard(h: String?, final: Boolean) {
        if (h == null) return
        val raw = try { JSONObject(h).let { it.optString("text").ifBlank { it.optString("partial") } } }
            catch (_: Exception) { h }
        val text = raw.lowercase().trim()
        when (state) {
            S.WAKE -> if (text.contains("jarvis")) {
                stopVosk(); beep()
                main.postDelayed({ startCommand(0) }, 250)
            }
            S.SPEAK -> {
                // Jarvis' eigene Stimme aus dem Lautsprecher wurde vorher oft als „Stopp“ erkannt
                // und hat ihn mitten im Satz beendet. Jetzt zählt nur ein einzeln gesagtes Wort.
                if (!final) return
                if (text == "stop") {
                    Log.i(TAG, "barge-in: Stopp – Jarvis schweigt")
                    addLog("du", "Stopp")
                    interrupt()
                    brain.clearPending()
                    setStatus("Angehalten")
                    startWake()
                } else if (text == "jarvis") {
                    talkNow()
                }
            }
            else -> {}
        }
    }

    private fun startVosk(grammar: String) {
        stopVosk()
        val m = model ?: return
        try {
            val r = Recognizer(m, 16000f, grammar)
            rec = r
            vosk = SpeechService(r, 16000f).also { it.startListening(voskListener) }
        } catch (e: Exception) {
            Log.e(TAG, "Vosk-Start", e)
            stopVosk()
        }
    }

    private fun stopVosk() {
        try { vosk?.stop() } catch (_: Exception) {}
        try { vosk?.shutdown() } catch (_: Exception) {}
        vosk = null
        try { rec?.close() } catch (_: Exception) {}
        rec = null
    }

    private fun startWake() {
        releaseFocus()
        if (!running) return
        state = S.WAKE
        phase = "wake"
        if (model == null) {
            setStatus("Bereit – tippe auf den Kern (Weckwort noch nicht geladen)")
            return
        }
        startVosk("[\"jarvis\", \"hey jarvis\", \"[unk]\"]")
        setStatus(if (vosk != null) "Hört auf „Jarvis“" else "Bereit – tippe auf den Kern")
    }

    // ---------- Befehl aufnehmen (Android-Spracherkennung) ----------

    private fun startCommand(attempt: Int) {
        if (!running) return
        stopVosk()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            say("Auf diesem Handy ist keine Spracherkennung verfügbar. Installiere oder aktiviere die Google-App.", listenAfter = false)
            return
        }
        grabFocus()
        state = S.COMMAND
        phase = "listen"
        setStatus("Ich höre …")
        sr?.let { finish(it) }
        val s = try { SpeechRecognizer.createSpeechRecognizer(this) } catch (e: Exception) {
            Log.e(TAG, "createSpeechRecognizer", e); null
        }
        if (s == null) { setStatus("Spracherkennung startet nicht"); startWake(); return }
        sr = s
        var speechStarted = false
        var softStopped = false
        // Eigene Sprechende-Erkennung: Manche Handys (und Emulatoren) melden nie „Ende der Sprache“.
        // Wir messen selbst die Lautstärke und beenden die Aufnahme nach kurzer Stille.
        var floor = Float.MAX_VALUE
        var lastLoud = 0L
        var loudSeen = false
        var wordsSeen = false   // Spracherkennung hat echte Wörter erkannt (nicht nur Lärm)
        val readyAt = SystemClock.elapsedRealtime()
        fun softStop(reason: String) {
            if (sr !== s || state != S.COMMAND || softStopped) return
            softStopped = true
            Log.i(TAG, "endpoint: $reason – Aufnahme beendet")
            try { s.stopListening() } catch (_: Exception) {}
        }
        val watchdog = Runnable {
            // Letzte Sicherung, falls auch nach stopListening kein Ergebnis kommt
            if (sr === s && state == S.COMMAND) {
                if (softStopped) Log.i(TAG, "endpoint: kein Ergebnis nach dem Stopp – zurück zum Weckwort")
                else Log.w(TAG, "Spracherkennung hing – Abbruch (speechStarted=$speechStarted)")
                finish(s)
                if (softStopped) { setStatus("Nichts verstanden"); startWake(); return@Runnable }
                if (!speechStarted && attempt == 0) main.postDelayed({ startCommand(1) }, 500)
                else { setStatus("Nichts gehört"); startWake() }
            }
        }
        val silenceCheck = object : Runnable {
            override fun run() {
                if (sr !== s || state != S.COMMAND || softStopped) return
                val now = SystemClock.elapsedRealtime()
                when {
                    loudSeen && now - lastLoud > 1_000 -> softStop("Stille nach dem Sprechen")
                    !loudSeen && now - readyAt > 6_000 -> softStop("keine Sprache gehört")
                    // Nur Geräusche (Motor, Rauschen), aber kein einziges Wort: nicht ewig weiter zuhören
                    !wordsSeen && now - readyAt > 7_000 -> softStop("nur Geräusche, keine Worte")
                    // Wer wirklich spricht (z. B. eine längere Nachricht diktiert), bekommt mehr Zeit
                    now - readyAt > 15_000 -> softStop("Höchstdauer erreicht")
                }
                if (softStopped) {
                    main.removeCallbacks(watchdog)
                    main.postDelayed(watchdog, 3_000)
                } else main.postDelayed(this, 200)
            }
        }
        s.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onResults(results: Bundle?) {
                if (sr !== s) return
                main.removeCallbacks(watchdog)
                main.removeCallbacks(silenceCheck)
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                finish(s)
                if (t.isNullOrBlank()) { setStatus("Nichts verstanden"); startWake() } else handleText(t)
            }
            override fun onError(error: Int) {
                if (sr !== s) return
                main.removeCallbacks(watchdog)
                main.removeCallbacks(silenceCheck)
                finish(s)
                Log.w(TAG, "Spracherkennung Fehler $error (Versuch $attempt)")
                val retry = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_AUDIO || error == 11 /* ERROR_SERVER_DISCONNECTED */
                if (retry && attempt == 0 && !softStopped) {
                    main.postDelayed({ startCommand(1) }, 700)
                    return
                }
                brain.clearPending()
                setStatus(when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Nichts verstanden"
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Spracherkennung: kein Internet"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mikrofon-Berechtigung fehlt"
                    else -> "Spracherkennung-Fehler $error"
                })
                startWake()
            }
            override fun onReadyForSpeech(params: Bundle?) { setStatus("Ich höre … sprich jetzt") }
            override fun onBeginningOfSpeech() {
                speechStarted = true
            }
            override fun onRmsChanged(rmsdB: Float) {
                if (rmsdB < floor) floor = rmsdB
                // deutlich lauter als das Grundrauschen = es wird gesprochen
                if (rmsdB > floor + 5f && rmsdB > 2f) { loudSeen = true; lastLoud = SystemClock.elapsedRealtime() }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                // Nach dem Sprechen höchstens 5 s auf das Ergebnis warten
                main.removeCallbacks(silenceCheck)
                main.removeCallbacks(watchdog)
                main.postDelayed(watchdog, 5_000)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.let { if (it.isNotBlank()) { wordsSeen = true; loudSeen = true; lastLoud = SystemClock.elapsedRealtime(); setStatus("„$it …“") } }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val lang = Prefs.lang(this)
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
        try {
            s.startListening(i)
            main.postDelayed(silenceCheck, 300)
            main.postDelayed(watchdog, 19_000)
        } catch (e: Exception) {
            Log.e(TAG, "startListening", e)
            finish(s)
            setStatus("Spracherkennung startet nicht")
            startWake()
        }
    }

    private fun finish(s: SpeechRecognizer) {
        try { s.cancel() } catch (_: Exception) {}
        try { s.destroy() } catch (_: Exception) {}
        if (sr === s) sr = null
    }

    // ---------- Verstehen & Sprechen ----------

    private fun handleText(raw: String) {
        val text = raw.trim()
        val norm = text.lowercase(Locale.GERMAN).trim().trimEnd('.', '!', '?')
        if (CANCEL_WORDS.matches(norm)) {
            addLog("du", text)
            brain.clearPending()
            brain.reset()
            setStatus("Abgebrochen")
            startWake()
            return
        }
        if (QUIT_WORDS.matches(norm)) {
            addLog("du", text)
            quit()
            return
        }
        think(text)
    }

    private fun think(text: String) {
        state = S.THINK
        phase = "think"
        addLog("du", text)
        grabFocus()
        setStatus("„$text“ – denke nach …")
        val id = ++thinkId
        exec.execute {
            val answer = try {
                brain.handle(text)
            } catch (e: Exception) {
                Log.e(TAG, "Brain", e)
                "Da ist was schiefgegangen. ${e.message ?: ""}".trim()
            }
            main.post { if (running && id == thinkId) say(answer) }
        }
    }

    private fun say(text: String, listenAfter: Boolean = text.trim().endsWith("?"), quitAfter: Boolean = false) {
        state = S.SPEAK
        phase = "speak"
        addLog("jarvis", text)
        grabFocus()
        setStatus("Jarvis: $text")
        val id = if (quitAfter) "quit" else if (listenAfter) "ask" else "done"
        if (!ttsReady) {
            // Sprachausgabe startet noch: Antwort merken und sprechen, sobald sie bereit ist
            pendingSay = Triple(text, listenAfter, quitAfter)
            main.postDelayed({ if (pendingSay?.first == text && !ttsReady) { pendingSay = null; afterSpeak(id) } }, 4_000)
            return
        }
        speakNow(text, id, quitAfter)
    }

    private fun speakNow(text: String, id: String, quitAfter: Boolean) {
        if (voiceDirty) applyVoice()
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        // Während Jarvis spricht: „Stop“ oder „Jarvis“ unterbricht (nur mit Weckwort-Modell möglich).
        if (!quitAfter) main.postDelayed({ if (state == S.SPEAK) startVosk("[\"stop\", \"jarvis\", \"[unk]\"]") }, 250)
    }

    /** Übernimmt Sprache, Stimme, Tempo und Tonhöhe aus den Einstellungen. */
    private fun applyVoice() {
        if (!ttsReady) return
        try {
            val loc = Locale.forLanguageTag(Prefs.lang(this))
            tts.language = loc
            val wanted = Prefs.voice(this)
            if (wanted.isNotBlank()) tts.voices?.firstOrNull { it.name == wanted }?.let { tts.voice = it }
            tts.setSpeechRate(Prefs.rate(this))
            tts.setPitch(Prefs.pitch(this))
            voiceDirty = false
            Log.i(TAG, "applyVoice: lang=${Prefs.lang(this)} voice=${tts.voice?.name} rate=${Prefs.rate(this)} pitch=${Prefs.pitch(this)}")
        } catch (e: Exception) { Log.e(TAG, "applyVoice", e) }
    }

    override fun onInit(result: Int) {
        if (result != TextToSpeech.SUCCESS) { Log.e(TAG, "TTS init $result"); return }
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post { afterSpeak(utteranceId) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { afterSpeak(utteranceId) } }
        })
        ttsReady = true
        applyVoice()
        pendingSay?.let { (t, listen, q) ->
            pendingSay = null
            if (running && state == S.SPEAK) speakNow(t, if (q) "quit" else if (listen) "ask" else "done", q)
        }
    }

    private fun afterSpeak(id: String?) {
        if (!running || state != S.SPEAK) return
        stopVosk()
        when (id) {
            "quit" -> stopSelf()
            "ask" -> { beep(); main.postDelayed({ startCommand(0) }, 250) }
            else -> startWake()
        }
    }

    private fun announce(c: Conv) {
        if (!running || !Prefs.announce(this) || state != S.WAKE) return
        val last = c.lines.lastOrNull() ?: return
        stopVosk()
        brain.setPending("Gerade vorgelesen: Neue Nachricht von ${c.title} (${c.app}): $last")
        brain.rememberChat(c.title)
        say("Neue Nachricht von ${c.title}: $last. Willst du antworten?", listenAfter = true)
    }

    // ---------- Hilfen ----------

    private fun beep() {
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150) } catch (_: Exception) {}
    }

    private fun grabFocus() {
        if (focus != null) return
        val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
            .build()
        try { am.requestAudioFocus(f) } catch (_: Exception) {}
        focus = f
    }

    private fun releaseFocus() {
        focus?.let { try { am.abandonAudioFocusRequest(it) } catch (_: Exception) {} }
        focus = null
    }

    private fun setStatus(s: String) {
        status = s
        Log.i(TAG, "status: $s")
        onStatus?.invoke(s)
        if (running) {
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(s))
            } catch (_: Exception) {}
        }
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL, "Jarvis", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val talk = PendingIntent.getService(this, 1, Intent(this, JarvisService::class.java).setAction(ACTION_TALK), flags)
        val stop = PendingIntent.getService(this, 2, Intent(this, JarvisService::class.java).setAction(ACTION_STOP), flags)
        val open = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), flags)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Jarvis")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Sprechen", talk)
            .addAction(0, "Beenden", stop)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
