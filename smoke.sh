#!/bin/bash
# Automatischer Emulator-Test für Jarvis.
# Startet App und Dienst, lädt das Weckwort, schickt Befehle und prüft die Antworten im Log.
# Fehlt ein erwartetes Ergebnis oder stürzt die App ab, schlägt der Test fehl.
APK="$1"
OUT=test-out
mkdir -p "$OUT"
adb wait-for-device
adb install -r -g "$APK" > "$OUT/install.txt" 2>&1
adb shell appops set de.justin.jarvis SYSTEM_ALERT_WINDOW allow
adb logcat -c

cmd() { adb shell "am start --activity-single-top -n de.justin.jarvis/.MainActivity --es cmd '$1'" > /dev/null; }
open_app() { adb shell "am start --activity-single-top -n de.justin.jarvis/.MainActivity" > /dev/null; }
log() { adb logcat -d -s JarvisTest:V; }
mark() { adb shell log -t JarvisTest "'=== $1 ==='"; }
wait_for() { # Muster, Sekunden
  for i in $(seq 1 "$2"); do log | grep -qE "$1" && return 0; sleep 1; done; return 1
}

open_app
sleep 12
adb exec-out screencap -p > "$OUT/1-start.png"

cmd __voices; sleep 3
cmd __model
wait_for "test-model: (geladen|Fehler)" 180

mark "Start mit Weckwort"
cmd start
wait_for "Hört auf „Jarvis“|Weckwort noch nicht geladen" 30

mark "Sprechen direkt nach dem Start"
cmd stop; sleep 4
cmd start; sleep 1
cmd talk
sleep 40

mark "Offline-Befehle"
cmd "Wie spät ist es"; sleep 7
cmd "Stell einen Timer auf 1 Minute"; sleep 7
cmd "Antworte Lynn, bin gleich da, Herz-Emoji"; sleep 5
cmd "nein"; sleep 6
cmd "abbrechen"; sleep 4
cmd "Navigiere nach Hause"; sleep 7

mark "Stimme und Sprache"
cmd "__settings lang=en-US;rate=1.5;pitch=0.8"; sleep 3
cmd "Wie spät ist es"; sleep 8
cmd "__settings lang=de-DE;rate=1.0;pitch=1.0"; sleep 3

mark "KI aus mit Schlüssel"
cmd "__settings geminiKey=AIzaTEST123;useAi=false"; sleep 2
cmd "Wie spät ist es"; sleep 7
mark "KI an mit falschem Schlüssel"
cmd "__settings useAi=true"; sleep 2
cmd "Erzähl mir einen Witz"; sleep 25
cmd "__settings geminiKey=;useAi=true"; sleep 2

mark "Sprechen und Spracherkennung"
cmd talk
sleep 40

mark "Stopp waehrend Jarvis spricht"
cmd "Lies meine Nachrichten"; sleep 1
cmd "Stopp"; sleep 6

open_app; sleep 5
adb exec-out screencap -p > "$OUT/2-nach-befehlen.png"

adb logcat -d -v time > "$OUT/logcat.txt"
log > "$OUT/jarvis-log.txt"

# ---------- Prüfungen ----------
FAIL=0
: > "$OUT/result.txt"
check() { # Beschreibung, Muster
  if grep -qE "$2" "$OUT/jarvis-log.txt"; then echo "OK    $1" >> "$OUT/result.txt"
  else echo "FEHLT $1  (erwartet: $2)" >> "$OUT/result.txt"; FAIL=1; fi
}
# Nach jedem „talk“ muss Jarvis wieder bereit sein (keine hängende Aufnahme)
check_talk_returns() {
  if awk '/test-cmd: talk/{t=1; next} t && /status: (Hört auf|Bereit|Nichts|Spracherkennung)/{ok++; t=0} END{exit !(ok>=2)}' "$OUT/jarvis-log.txt"; then
    echo "OK    Spracherkennung kehrt nach dem Zuhören zurück (2x, auch direkt nach dem Start)" >> "$OUT/result.txt"
  else
    echo "FEHLT Spracherkennung kehrt nicht zurück" >> "$OUT/result.txt"; FAIL=1
  fi
}

check "Stimmenliste wird geliefert" "test-voices de-DE: \["
check "Weckwort-Modell geladen und aktiv" "Hört auf „Jarvis“"
check "Uhrzeit offline" "jarvis: Es ist [0-9]{2}:[0-9]{2} Uhr"
check "Timer" "jarvis: Timer auf 1 Minute gestellt"
check "Antworten mit Emoji vorbereitet" "jarvis: Ich schicke an Lynn: bin gleich da ❤️. Senden\?"
check "Antwort verworfen mit nein" "jarvis: Okay, nicht gesendet"
check "Abbrechen" "status: Abgebrochen"
check "Fehlende Heimadresse erklärt" "Adresse für Zuhause fehlt"
check "Sprache/Tempo/Tonhöhe übernommen" "applyVoice: lang=en-US .*rate=1.5 pitch=0.8"
check "KI aus = offline trotz Schlüssel" "test-settings: .*\"useAi\":false"
check "KI-Fehler sauber gemeldet" "Schlüssel stimmt nicht|KI gerade nicht|überlastet|schiefgegangen"
check "Stopp beendet Jarvis" "quit: Jarvis wird beendet"
check "Dienst wirklich beendet" "Dienst beendet"
check_talk_returns

if grep -q "FATAL EXCEPTION" "$OUT/logcat.txt"; then
  echo "ABSTURZ:" >> "$OUT/result.txt"
  grep -A 30 "FATAL EXCEPTION" "$OUT/logcat.txt" >> "$OUT/result.txt"
  FAIL=1
else
  echo "OK    Kein Absturz" >> "$OUT/result.txt"
fi
cat "$OUT/result.txt"
exit $FAIL
