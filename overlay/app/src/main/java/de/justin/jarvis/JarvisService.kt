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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import java.util.Locale
import java.util.concurrent.Executors
import org.vosk.android.RecognitionListener as VoskListener

/**
 * Läuft im Hintergrund: hört auf „Jarvis“, nimmt dann den Befehl auf,
 * fragt Claude und spricht die Antwort.
 */
class JarvisService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_TALK = "de.justin.jarvis.TALK"
        const val ACTION_STOP = "de.justin.jarvis.STOP"
        const val ACTION_TEXT = "de.justin.jarvis.TEXT"
        const val EXTRA_TEXT = "text"
        private const val CHANNEL = "jarvis"
        private const val NOTIF_ID = 1

        @Volatile var running = false
        @Volatile var status = "Aus"
        @Volatile var onStatus: ((String) -> Unit)? = null
        @Volatile var phase = "off"   // off, wake, listen, think, speak

        /** Gesprächsverlauf für die Oberfläche: (wer, Text, Zeit). */
        val log = mutableListOf<Triple<String, String, Long>>()
        var commandsToday = 0
        private var commandsDay = -1

        fun addLog(who: String, text: String) = synchronized(log) {
            log.add(Triple(who, text, System.currentTimeMillis()))
            while (log.size > 40) log.removeAt(0)
            if (who == "du") {
                val day = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_YEAR)
                if (day != commandsDay) { commandsDay = day; commandsToday = 0 }
                commandsToday++
            }
        }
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
            setStatus("Konnte nicht starten: Mikrofon-Berechtigung fehlt?")
            stopSelf()
            return
        }
        running = true
        tts = TextToSpeech(this, this)
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (_: Exception) { null }
        MessageStore.listener = { c -> main.post { announce(c) } }
        setStatus("Lade Weckwort …")
        exec.execute {
            val dir = ModelFiles.dir(this)
            if (dir != null) {
                try { model = Model(dir.absolutePath) } catch (_: Exception) { model = null }
            }
            main.post { if (running && state == S.OFF) startWake() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_TALK -> main.post {
                if (state == S.WAKE || state == S.OFF) {
                    stopWake(); beep(); main.postDelayed({ startCommand() }, 300)
                }
            }
            ACTION_TEXT -> intent.getStringExtra(EXTRA_TEXT)?.let { t ->
                main.post { if (state == S.WAKE || state == S.OFF) { stopWake(); think(t) } }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        state = S.OFF
        main.removeCallbacksAndMessages(null)
        MessageStore.listener = null
        stopWake()
        try { sr?.destroy() } catch (_: Exception) {}
        sr = null
        if (::tts.isInitialized) tts.shutdown()
        tone?.release()
        releaseFocus()
        exec.execute { try { model?.close() } catch (_: Exception) {} }
        exec.shutdown()
        status = "Aus"
        phase = "off"
        onStatus?.invoke(status)
        super.onDestroy()
    }

    // ---------- Weckwort (offline, Vosk) ----------

    private val wakeListener = object : VoskListener {
        override fun onPartialResult(hypothesis: String?) = check(hypothesis)
        override fun onResult(hypothesis: String?) = check(hypothesis)
        override fun onFinalResult(hypothesis: String?) {}
        override fun onError(exception: Exception?) { setStatus("Weckwort-Fehler: ${exception?.message}") }
        override fun onTimeout() {}
    }

    private fun check(h: String?) {
        if (state != S.WAKE || h == null) return
        if (h.contains("jarvis")) {
            stopWake()
            beep()
            main.postDelayed({ startCommand() }, 300)
        }
    }

    private fun startWake() {
        releaseFocus()
        if (!running) return
        state = S.WAKE
        phase = "wake"
        val m = model
        if (m == null) {
            setStatus("Bereit – tippe auf „Sprechen“ (Weckwort noch nicht geladen)")
            return
        }
        try {
            val r = Recognizer(m, 16000f, "[\"jarvis\", \"hey jarvis\", \"[unk]\"]")
            rec = r
            vosk = SpeechService(r, 16000f).also { it.startListening(wakeListener) }
            setStatus("Hört auf „Jarvis“")
        } catch (e: Exception) {
            setStatus("Mikrofon belegt – tippe auf „Sprechen“")
        }
    }

    private fun stopWake() {
        try { vosk?.stop(); vosk?.shutdown() } catch (_: Exception) {}
        vosk = null
        try { rec?.close() } catch (_: Exception) {}
        rec = null
    }

    // ---------- Befehl aufnehmen (Google-Spracherkennung, Deutsch) ----------

    private fun startCommand() {
        if (!running) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            say("Auf diesem Handy ist keine Spracherkennung verfügbar.", listenAfter = false)
            return
        }
        grabFocus()
        state = S.COMMAND
        phase = "listen"
        setStatus("Ich höre …")
        try { sr?.destroy() } catch (_: Exception) {}
        val s = SpeechRecognizer.createSpeechRecognizer(this)
        sr = s
        s.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onResults(results: Bundle?) {
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                finish(s)
                if (t.isNullOrBlank()) startWake() else think(t)
            }
            override fun onError(error: Int) {
                finish(s)
                brain.clearPending()
                setStatus("Nichts verstanden")
                startWake()
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.let { if (it.isNotBlank()) setStatus("„$it …“") }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        s.startListening(i)
    }

    private fun finish(s: SpeechRecognizer) {
        try { s.destroy() } catch (_: Exception) {}
        if (sr === s) sr = null
    }

    // ---------- Denken & Sprechen ----------

    private fun think(text: String) {
        state = S.THINK
        phase = "think"
        addLog("du", text)
        grabFocus()
        setStatus("„$text“ – denke nach …")
        exec.execute {
            val answer = try {
                brain.handle(text)
            } catch (e: Exception) {
                "Da ist was schiefgegangen. ${e.message ?: ""}".trim()
            }
            main.post { if (running) say(answer) }
        }
    }

    private fun say(text: String, listenAfter: Boolean = text.trim().endsWith("?")) {
        state = S.SPEAK
        phase = "speak"
        addLog("jarvis", text)
        grabFocus()
        setStatus("Jarvis: $text")
        if (!ttsReady) {
            main.postDelayed({ if (listenAfter) startCommand() else startWake() }, 600)
            return
        }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, if (listenAfter) "ask" else "done")
    }

    override fun onInit(result: Int) {
        if (result != TextToSpeech.SUCCESS) return
        tts.language = Locale.GERMANY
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
    }

    private fun afterSpeak(id: String?) {
        if (!running || state != S.SPEAK) return
        if (id == "ask") main.postDelayed({ startCommand() }, 200) else startWake()
    }

    private fun announce(c: Conv) {
        if (!running || !Prefs.announce(this) || state != S.WAKE) return
        val last = c.lines.lastOrNull() ?: return
        stopWake()
        brain.setPending("Gerade vorgelesen: Neue Nachricht von ${c.title} (${c.app}): $last")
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
        am.requestAudioFocus(f)
        focus = f
    }

    private fun releaseFocus() {
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
    }

    private fun setStatus(s: String) {
        status = s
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
