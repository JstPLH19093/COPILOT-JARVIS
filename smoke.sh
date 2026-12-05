#!/bin/bash
# Automatischer Emulator-Test für Jarvis: startet App und Dienst, schickt Befehle, sucht Abstürze.
APK="$1"
OUT=test-out
mkdir -p "$OUT"
adb wait-for-device
adb install -r -g "$APK" > "$OUT/install.txt" 2>&1
adb shell appops set de.justin.jarvis SYSTEM_ALERT_WINDOW allow
adb logcat -c
# Befehl an die App schicken (Text in einfachen Anführungszeichen, damit Leerzeichen erhalten bleiben)
cmd() { adb shell "am start --activity-single-top -n de.justin.jarvis/.MainActivity --es cmd '$1'"; }
open_app() { adb shell "am start --activity-single-top -n de.justin.jarvis/.MainActivity"; }
open_app
sleep 12
adb exec-out screencap -p > "$OUT/1-start.png"
cmd start
sleep 8
for c in "Wie spät ist es" "Stell einen Timer auf 1 Minute" "Antworte Lynn, bin gleich da, Herz-Emoji" "nein" "Lies meine Nachrichten" "Termine heute" "Navigiere nach Hause" "Stopp" "talk"; do
  cmd "$c"
  sleep 8
done
sleep 15
open_app
sleep 4
adb exec-out screencap -p > "$OUT/2-nach-befehlen.png"
cmd "Jarvis beenden"
sleep 6
adb shell pidof de.justin.jarvis > "$OUT/pid.txt"
adb logcat -d -v time > "$OUT/logcat.txt"
grep -E "JarvisTest|AndroidRuntime|FATAL" "$OUT/logcat.txt" > "$OUT/jarvis-log.txt"
if grep -q "FATAL EXCEPTION" "$OUT/logcat.txt"; then
  echo "ABSTURZ" > "$OUT/result.txt"
  grep -A 30 "FATAL EXCEPTION" "$OUT/logcat.txt" >> "$OUT/result.txt"
  exit 1
fi
echo "OK" > "$OUT/result.txt"
exit 0
