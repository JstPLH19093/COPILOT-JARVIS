package de.justin.jarvis

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Zuhause: Samsung-Fernseher (WebSocket im WLAN) und WiZ-Lampen (UDP im WLAN).
 * Alles lokal – ohne Internet, ohne Konto.
 */
object Home {
    private const val TAG = "JarvisHome"
    private const val WIZ_PORT = 38899

    val APPS = mapOf(
        "netflix" to "3201907018807", "youtube" to "111299001912", "prime" to "3201910019365",
        "disney" to "3201901017640", "spotify" to "3201606009684", "appletv" to "3201807016597",
    )
    private val APP_NAMES = mapOf("netflix" to "Netflix", "youtube" to "YouTube", "prime" to "Prime Video",
        "disney" to "Disney Plus", "spotify" to "Spotify", "appletv" to "Apple TV")

    // ---------------- Einstellungen ----------------
    private fun sp(c: Context) = c.getSharedPreferences("jarvis_home", Context.MODE_PRIVATE)
    fun tvIp(c: Context) = sp(c).getString("tvIp", "10.96.91.173")!!.trim()
    fun tvMac(c: Context) = sp(c).getString("tvMac", "28:e6:a9:45:65:4c")!!.trim()
    private fun tvToken(c: Context) = sp(c).getString("tvToken", "")!!
    fun lights(c: Context): JSONArray = try { JSONArray(sp(c).getString("lights", "[]")) } catch (e: Exception) { JSONArray() }

    fun saveSettings(c: Context, j: JSONObject) {
        val e = sp(c).edit()
        if (j.has("tvIp")) {
            val ip = j.optString("tvIp").trim()
            if (ip != tvIp(c)) { e.putString("tvIp", ip).putString("tvToken", "").putString("tvMac", ""); closeTv() }
        }
        if (j.has("lights")) e.putString("lights", j.optJSONArray("lights")?.toString() ?: "[]")
        e.apply()
    }

    // ---------------- Zustand für die Oberfläche ----------------
    private val lightState = mutableMapOf<String, JSONObject>()
    private fun st(id: String) = lightState.getOrPut(id) { JSONObject().put("on", false).put("brightness", 80).put("temp", 2700) }

    fun state(c: Context): JSONObject {
        val ls = JSONArray()
        val list = lights(c)
        for (i in 0 until list.length()) {
            val l = list.getJSONObject(i)
            val s = st(l.optString("id"))
            ls.put(JSONObject(l.toString()).put("on", s.optBoolean("on")).put("brightness", s.optInt("brightness", 80))
                .put("color", s.optJSONArray("color")).put("temp", s.optInt("temp", 2700)).put("reachable", s.optBoolean("reachable", true)))
        }
        return JSONObject().put("tvIp", tvIp(c)).put("tvPaired", tvToken(c).isNotBlank()).put("tvOn", tvOnCache).put("lights", ls)
    }

    // ---------------- WiZ-Lampen ----------------
    private fun withMulticast(c: Context, block: () -> Unit) {
        val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wm.createMulticastLock("jarvis-wiz").apply { setReferenceCounted(false); acquire() }
        try { block() } finally { try { lock.release() } catch (_: Exception) {} }
    }

    private fun wizSend(ip: String, method: String, params: JSONObject): JSONObject? {
        val msg = JSONObject().put("method", method).put("params", params).toString().toByteArray()
        repeat(3) {
            try {
                DatagramSocket().use { s ->
                    s.soTimeout = 800
                    s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(ip), WIZ_PORT))
                    val buf = ByteArray(2048)
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    return JSONObject(String(p.data, 0, p.length))
                }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun broadcasts(): List<InetAddress> {
        val out = mutableListOf(InetAddress.getByName("255.255.255.255"))
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                ni.interfaceAddresses.forEach { a -> a.broadcast?.let { out.add(it) } }
            }
        } catch (_: Exception) {}
        return out.distinct()
    }

    /** Sucht WiZ-Lampen im WLAN und nimmt neue in die Liste auf. */
    fun discover(c: Context): Int {
        val found = mutableMapOf<String, String>() // ip -> mac
        withMulticast(c) {
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    s.soTimeout = 400
                    val msg = """{"method":"getPilot","params":{}}""".toByteArray()
                    broadcasts().forEach { b -> try { s.send(DatagramPacket(msg, msg.size, b, WIZ_PORT)) } catch (_: Exception) {} }
                    val end = System.currentTimeMillis() + 2500
                    val buf = ByteArray(2048)
                    while (System.currentTimeMillis() < end) {
                        try {
                            val p = DatagramPacket(buf, buf.size)
                            s.receive(p)
                            val j = JSONObject(String(p.data, 0, p.length))
                            val r = j.optJSONObject("result") ?: continue
                            found[p.address.hostAddress ?: continue] = r.optString("mac")
                            st(r.optString("mac").ifBlank { p.address.hostAddress ?: "" }).put("on", r.optBoolean("state"))
                                .put("brightness", r.optInt("dimming", 80))
                        } catch (_: java.net.SocketTimeoutException) {}
                    }
                }
            } catch (e: Exception) { Log.w(TAG, "discover: ${e.message}") }
        }
        val list = lights(c)
        found.forEach { (ip, mac) ->
            var known = false
            for (i in 0 until list.length()) {
                val l = list.getJSONObject(i)
                if ((mac.isNotBlank() && l.optString("mac") == mac) || l.optString("ip") == ip) { l.put("ip", ip); known = true }
            }
            if (!known) list.put(JSONObject().put("id", mac.ifBlank { ip }).put("name", "Lampe ${list.length() + 1}").put("room", "").put("ip", ip).put("mac", mac))
        }
        sp(c).edit().putString("lights", list.toString()).apply()
        Log.i(TAG, "discover: ${found.size} Lampen")
        return found.size
    }

    /** set: on, brightness, color [r,g,b], temp, delta */
    private fun setLight(l: JSONObject, on: Boolean?, brightness: Int?, color: IntArray?, temp: Int?, delta: Int): Boolean {
        val id = l.optString("id")
        val s = st(id)
        val p = JSONObject()
        if (on == false) {
            p.put("state", false)
        } else {
            p.put("state", true)
            val b = brightness ?: if (delta != 0) (s.optInt("brightness", 80) + delta).coerceIn(10, 100) else null
            if (b != null) p.put("dimming", b.coerceIn(10, 100))
            if (color != null) { p.put("r", color[0]).put("g", color[1]).put("b", color[2]) }
            else if (temp != null) p.put("temp", temp.coerceIn(2200, 6500))
        }
        val ok = wizSend(l.optString("ip"), "setPilot", p) != null
        s.put("reachable", ok)
        if (ok) {
            s.put("on", on != false)
            if (p.has("dimming")) s.put("brightness", p.getInt("dimming"))
            if (color != null) s.put("color", JSONArray(color.toList())).remove("temp")
            if (temp != null && color == null) { s.put("temp", temp); s.remove("color") }
        }
        return ok
    }

    /** Für die Knöpfe der Oberfläche. */
    fun lightAction(c: Context, j: JSONObject): String {
        val color = j.optJSONArray("color")?.let { a -> IntArray(3) { a.optInt(it) } }
        return runLights(c, if (j.optString("id") == "all") null else listOf(j.optString("id")),
            if (j.has("on")) j.optBoolean("on") else null, if (j.has("brightness")) j.optInt("brightness") else null,
            color, if (j.has("temp")) j.optInt("temp") else null, j.optInt("delta", 0))
    }

    private fun runLights(c: Context, ids: List<String>?, on: Boolean?, brightness: Int?, color: IntArray?, temp: Int?, delta: Int): String {
        val list = lights(c)
        val targets = (0 until list.length()).map { list.getJSONObject(it) }.filter { ids == null || it.optString("id") in ids }
        if (targets.isEmpty()) return if (list.length() == 0) "Es sind noch keine Lampen eingerichtet. Such sie im Tab Zuhause." else "Diese Lampe kenne ich nicht."
        var failed = emptyList<String>()
        withMulticast(c) {
            val threads = targets.map { l -> Thread { if (!setLight(l, on, brightness, color, temp, delta)) synchronized(this) { failed = failed + l.optString("name") } } }
            threads.forEach { it.start() }; threads.forEach { it.join(4000) }
        }
        val who = if (ids == null) (if (targets.size > 1) "Alle Lichter" else "Das Licht") else targets.joinToString(" und ") { it.optString("name") }
        val one = targets.size == 1
        var msg = when {
            on == false -> "$who ${if (one) "ist" else "sind"} aus."
            color != null -> "$who ${if (one) "leuchtet" else "leuchten"} jetzt farbig."
            brightness != null -> "$who auf $brightness Prozent."
            delta > 0 -> "$who ${if (one) "ist" else "sind"} heller."
            delta < 0 -> "$who ${if (one) "ist" else "sind"} gedimmt."
            temp != null -> "$who auf ${if (temp < 3500) "warmes" else "kaltes"} Licht gestellt."
            else -> "$who ${if (one) "ist" else "sind"} an."
        }
        if (failed.isNotEmpty()) msg += " Nicht erreichbar: ${failed.joinToString(", ")}."
        if (failed.size == targets.size) msg = "Ich erreiche die Lampen nicht. Ist das Handy im selben WLAN?"
        return msg
    }

    // ---------------- Samsung-Fernseher ----------------
    @Volatile private var ws: WebSocket? = null
    @Volatile private var tvOnCache = false

    private val trustAll = object : X509TrustManager {
        @SuppressLint("TrustAllX509TrustManager") override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        @SuppressLint("TrustAllX509TrustManager") override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }
    // Nur für die Verbindung zum eigenen Fernseher im WLAN (er hat ein selbst signiertes Zertifikat).
    private val tvClient: OkHttpClient by lazy {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), SecureRandom()) }
        OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, trustAll).hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    }

    private fun closeTv() { try { ws?.close(1000, null) } catch (_: Exception) {}; ws = null }

    /** Liefert "on", "standby" oder null (aus / nicht erreichbar). Merkt sich die MAC-Adresse. */
    fun tvPower(c: Context): String? {
        val ip = tvIp(c); if (ip.isBlank()) return null
        return try {
            val con = URL("http://$ip:8001/api/v2/").openConnection() as HttpURLConnection
            con.connectTimeout = 1500; con.readTimeout = 1500
            val j = JSONObject(con.inputStream.bufferedReader().use { it.readText() })
            val d = j.optJSONObject("device") ?: JSONObject()
            val mac = d.optString("wifiMac")
            if (mac.isNotBlank() && tvMac(c).isBlank()) sp(c).edit().putString("tvMac", mac).apply()
            d.optString("PowerState", "on").lowercase(Locale.ROOT).also { tvOnCache = it == "on" }
        } catch (e: Exception) { tvOnCache = false; null }
    }

    private fun connect(c: Context): WebSocket {
        ws?.let { return it }
        val ip = tvIp(c); if (ip.isBlank()) throw IllegalStateException("Der Fernseher ist noch nicht eingerichtet. Trag seine IP-Adresse im Tab Zuhause ein.")
        val name = Base64.encodeToString("Jarvis Handy".toByteArray(), Base64.NO_WRAP)
        val token = tvToken(c)
        val url = "wss://$ip:8002/api/v2/channels/samsung.remote.control?name=$name" + if (token.isNotBlank()) "&token=$token" else ""
        val latch = CountDownLatch(1)
        var error: String? = null
        val socket = tvClient.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val j = JSONObject(text)
                    when (j.optString("event")) {
                        "ms.channel.connect" -> {
                            j.optJSONObject("data")?.optString("token")?.takeIf { it.isNotBlank() }?.let { sp(c).edit().putString("tvToken", it).apply() }
                            ws = webSocket; latch.countDown()
                        }
                        "ms.channel.unauthorized" -> { error = "Der Fernseher hat abgelehnt. Am Fernseher „Zulassen“ drücken."; latch.countDown() }
                    }
                } catch (_: Exception) {}
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (ws === webSocket) ws = null
                error = "Fernseher nicht erreichbar. Ist er an und im selben WLAN?"; latch.countDown()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (ws === webSocket) ws = null }
        })
        if (!latch.await(30, TimeUnit.SECONDS)) { socket.cancel(); throw IllegalStateException("Der Fernseher antwortet nicht. Beim ersten Mal am Fernseher „Zulassen“ drücken.") }
        error?.let { throw IllegalStateException(it) }
        return ws ?: throw IllegalStateException("Keine Verbindung zum Fernseher.")
    }

    private fun key(c: Context, k: String, times: Int = 1) {
        val s = connect(c)
        repeat(times) {
            s.send(JSONObject().put("method", "ms.remote.control").put("params", JSONObject()
                .put("Cmd", "Click").put("DataOfCmd", k).put("Option", "false").put("TypeOfRemote", "SendRemoteKey")).toString())
            if (times > 1) Thread.sleep(180)
        }
    }

    private fun launch(c: Context, app: String) {
        connect(c).send(JSONObject().put("method", "ms.channel.emit").put("params", JSONObject()
            .put("event", "ed.apps.launch").put("to", "host")
            .put("data", JSONObject().put("appId", APPS[app] ?: app).put("action_type", "DEEP_LINK"))).toString())
    }

    private fun wakeOnLan(c: Context) {
        val mac = tvMac(c).replace(Regex("[^0-9A-Fa-f]"), "")
        if (mac.length != 12) throw IllegalStateException("Ich kenne die MAC-Adresse des Fernsehers noch nicht. Schalte ihn einmal von Hand an, solange Jarvis läuft.")
        val m = ByteArray(6) { mac.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val pkt = ByteArray(102); for (i in 0 until 6) pkt[i] = 0xFF.toByte()
        for (i in 1..16) System.arraycopy(m, 0, pkt, i * 6, 6)
        DatagramSocket().use { s ->
            s.broadcast = true
            val targets = broadcasts() + listOfNotNull(tvIp(c).takeIf { it.isNotBlank() }?.let { InetAddress.getByName(it) })
            repeat(3) { targets.forEach { t -> try { s.send(DatagramPacket(pkt, pkt.size, t, 9)) } catch (_: Exception) {} } }
        }
    }

    /** op: power(value), key(key,times), app(app), digits(digits) */
    fun tvAction(c: Context, j: JSONObject): String = try {
        when (j.optString("op")) {
            "power" -> if (j.optBoolean("value")) {
                when (tvPower(c)) {
                    "on" -> "Der Fernseher ist schon an."
                    "standby" -> { key(c, "KEY_POWER"); "Fernseher wird eingeschaltet." }
                    else -> { wakeOnLan(c); tvOnCache = true; "Fernseher wird eingeschaltet." }
                }
            } else {
                if (tvPower(c) != "on") "Der Fernseher ist schon aus." else { key(c, "KEY_POWER"); closeTv(); tvOnCache = false; "Fernseher ist aus." }
            }
            "app" -> { launch(c, j.optString("app")); "Ich öffne ${APP_NAMES[j.optString("app")] ?: j.optString("app")}." }
            "digits" -> { j.optString("digits").forEach { d -> key(c, "KEY_$d") }; key(c, "KEY_ENTER"); "Ich schalte auf Kanal ${j.optString("digits")}." }
            else -> {
                val k = j.optString("key"); val n = j.optInt("times", 1)
                key(c, k, n)
                when (k) {
                    "KEY_VOLUP" -> if (n > 1) "$n Stufen lauter." else "Lauter."
                    "KEY_VOLDOWN" -> if (n > 1) "$n Stufen leiser." else "Leiser."
                    "KEY_MUTE" -> "Ton umgeschaltet."
                    "KEY_CHUP" -> "Nächster Sender."
                    "KEY_CHDOWN" -> "Vorheriger Sender."
                    "KEY_PAUSE" -> "Pause."
                    "KEY_PLAY" -> "Weiter."
                    else -> "Erledigt."
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "tv: ${e.message}")
        e.message ?: "Fernseher nicht erreichbar."
    }

    // ---------------- Szenen ----------------
    fun scene(c: Context, name: String): String = when (name) {
        "kino" -> { runLights(c, null, true, 15, null, 2200, 0); tvAction(c, JSONObject().put("op", "power").put("value", true)); "Kinomodus aktiviert. Viel Spaß beim Film." }
        "nacht" -> { runLights(c, null, false, null, null, null, 0); tvAction(c, JSONObject().put("op", "power").put("value", false)); "Alles aus. Gute Nacht, Justin." }
        "morgen" -> { runLights(c, null, true, 80, null, 4000, 0); "Willkommen. Das Licht ist an." }
        "party" -> { runLights(c, null, true, 100, intArrayOf(255, 0, 150), null, 0); "Partymodus an!" }
        "gemuetlich" -> { runLights(c, null, true, 40, null, 2400, 0); "Gemütliches Licht ist an." }
        else -> "Diese Szene kenne ich nicht."
    }

    // ---------------- Sprachbefehle ----------------
    private val COLORS = mapOf(
        "rot" to intArrayOf(255, 0, 0), "grün" to intArrayOf(0, 255, 0), "blau" to intArrayOf(0, 0, 255), "gelb" to intArrayOf(255, 200, 0),
        "orange" to intArrayOf(255, 100, 0), "lila" to intArrayOf(140, 0, 255), "violett" to intArrayOf(140, 0, 255), "pink" to intArrayOf(255, 0, 150),
        "rosa" to intArrayOf(255, 80, 160), "türkis" to intArrayOf(0, 255, 200), "cyan" to intArrayOf(0, 230, 255),
    )
    private val TEMPS = mapOf("warmweiß" to 2700, "warmweiss" to 2700, "warm" to 2700, "gemütlich" to 2400, "neutral" to 4000, "weiß" to 4000, "kaltweiß" to 6000, "kalt" to 6000, "tageslicht" to 6000)
    private val APP_WORDS = mapOf("netflix" to "netflix", "youtube" to "youtube", "you tube" to "youtube", "prime" to "prime", "amazon" to "prime", "disney" to "disney")
    private val NUM = mapOf("eins" to 1, "ein" to 1, "einen" to 1, "zwei" to 2, "drei" to 3, "vier" to 4, "fünf" to 5, "sechs" to 6, "sieben" to 7, "acht" to 8, "neun" to 9, "zehn" to 10, "zwanzig" to 20, "dreißig" to 30, "vierzig" to 40, "fünfzig" to 50, "sechzig" to 60, "siebzig" to 70, "achtzig" to 80, "neunzig" to 90, "hundert" to 100)

    private fun words(s: String) = " " + s.lowercase(Locale.GERMAN).replace("%", " prozent ").replace(Regex("[^\\p{L}0-9 ]"), " ").replace(Regex("\\s+"), " ").trim() + " "
    private fun has(t: String, vararg w: String) = w.any { t.contains(" $it ") }
    private fun part(t: String, vararg p: String) = p.any { t.contains(it) }
    private fun number(t: String): Int? = Regex(" (\\d{1,3}) ").find(t)?.groupValues?.get(1)?.toInt() ?: NUM.entries.firstOrNull { has(t, it.key) }?.value
    private fun onOff(t: String): Boolean? = when {
        has(t, "aus", "ausschalten", "ausmachen", "abschalten", "ab") -> false
        has(t, "an", "ein", "einschalten", "anmachen", "anschalten", "starten") -> true
        else -> null
    }

    private fun lightNames(c: Context): List<JSONObject> { val l = lights(c); return (0 until l.length()).map { l.getJSONObject(it) } }

    private fun domain(t: String, c: Context): String? {
        val question = Regex("^ (warum|wieso|weshalb|was|wer|wie|wo|wann|welche|erklär|erzähl) ").containsMatchIn(t)
        if (part(t, "fernseh", " tv ", "glotze", "kanal", "sender", "lauter", "leiser", "lautstärke", "stumm", " ton ") || APP_WORDS.keys.any { t.contains(" $it") }) {
            // „Öffne YouTube“ ohne Fernseher-Bezug lieber als Handy-App öffnen
            if (APP_WORDS.keys.any { t.contains(" $it") } && !part(t, "fernseh", " tv ", "glotze")) return null
            if (question && !part(t, "fernseh", " tv ")) return null
            return "tv"
        }
        if (question && !part(t, "licht", "lampe", "leuchte")) return null
        val names = lightNames(c)
        if (part(t, "licht", "lampe", "leuchte", "beleuchtung", "heller", "dunkler", "dimm") ||
            names.any { (it.optString("name").isNotBlank() && t.contains(words(it.optString("name")))) ||
                (it.optString("room").isNotBlank() && t.contains(words(it.optString("room")).trimEnd())) }) return "light"
        if (COLORS.keys.any { has(t, it) } && names.isNotEmpty()) return "light"
        return null
    }

    private fun parseLight(c: Context, t: String): String {
        val names = lightNames(c)
        var ids: List<String>? = null
        if (!has(t, "alle", "alles", "überall")) {
            val byName = names.filter { it.optString("name").isNotBlank() && t.contains(words(it.optString("name"))) }
            val byRoom = names.filter { it.optString("room").isNotBlank() && t.contains(words(it.optString("room")).trimEnd()) }
            if (byName.isNotEmpty()) ids = byName.map { it.optString("id") } else if (byRoom.isNotEmpty()) ids = byRoom.map { it.optString("id") }
        }
        val color = COLORS.entries.firstOrNull { has(t, it.key) }?.value
        val temp = if (color == null && !part(t, "heller")) TEMPS.entries.firstOrNull { has(t, it.key) }?.value else null
        val pct = Regex(" (\\d{1,3}) prozent").find(t)?.groupValues?.get(1)?.toInt() ?: if (part(t, "prozent")) number(t) else null
        val delta = when { pct != null -> 0; part(t, "heller") -> 25; part(t, "dunkler", "dimm") -> -25; else -> 0 }
        val oo = onOff(t)
        if (oo == false) return runLights(c, ids, false, null, null, null, 0)
        return runLights(c, ids, true, pct ?: if (part(t, "ganz hell", "volle helligkeit")) 100 else null, color, temp, delta)
    }

    private fun parseTv(c: Context, t: String): String {
        val n = number(t)
        fun tv(vararg kv: Pair<String, Any>) = tvAction(c, JSONObject().apply { kv.forEach { put(it.first, it.second) } })
        APP_WORDS.entries.firstOrNull { t.contains(" ${it.key}") }?.let { return tv("op" to "app", "app" to it.value) }
        if (part(t, "spotify") && part(t, "fernseh", " tv ")) return tv("op" to "app", "app" to "spotify")
        if (part(t, "lauter")) return tv("op" to "key", "key" to "KEY_VOLUP", "times" to (n ?: 3))
        if (part(t, "leiser")) return tv("op" to "key", "key" to "KEY_VOLDOWN", "times" to (n ?: 3))
        if (part(t, "stumm", "ton aus", "ton an")) return tv("op" to "key", "key" to "KEY_MUTE")
        if (part(t, "nächste", "kanal hoch", "sender hoch")) return tv("op" to "key", "key" to "KEY_CHUP")
        if (part(t, "vorherig", "kanal runter", "sender runter")) return tv("op" to "key", "key" to "KEY_CHDOWN")
        if (part(t, "kanal", "sender", "programm") && n != null) return tv("op" to "digits", "digits" to n.toString())
        if (part(t, "pause")) return tv("op" to "key", "key" to "KEY_PAUSE")
        val oo = onOff(t)
        return tv("op" to "power", "value" to (oo ?: true))
    }

    /** Versteht Licht-, Fernseher- und Szenenbefehle. null = kein Zuhause-Befehl. */
    fun handle(c: Context, raw: String): String? {
        var t = words(raw).replace(Regex(" (hey |hallo |ok )?jarvis "), " ")
        val scene = when {
            part(t, "kino", "filmabend", "filmmodus") -> "kino"
            part(t, "gute nacht", "alles aus") -> "nacht"
            part(t, "guten morgen", "bin zuhause", "bin zu hause", "bin wieder da") -> "morgen"
            part(t, "partymodus", "party licht", "partylicht") -> "party"
            part(t, "gemütliches licht", "gemütlich machen", "licht gemütlich") -> "gemuetlich"
            else -> null
        }
        // „Gute Nacht“ & Co. nur, wenn etwas eingerichtet ist – sonst normal antworten
        if (scene != null && (tvIp(c).isNotBlank() || lights(c).length() > 0)) return scene(c, scene)

        val parts = t.split(Regex(" und | dann ")).map { " ${it.trim()} " }
        val replies = mutableListOf<String>()
        var last: String? = null
        for (p in parts) {
            val d = domain(p, c) ?: last ?: continue
            replies.add(if (d == "tv") parseTv(c, p) else parseLight(c, p))
            last = d
        }
        if (replies.isEmpty()) return null
        Log.i(TAG, "home: ${replies.joinToString(" ")}")
        return replies.joinToString(" ")
    }
}
