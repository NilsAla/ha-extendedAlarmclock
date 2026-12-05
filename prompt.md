Ich möchte eine eigenständige Android-App bauen: "HA Extended Alarm Clock". Ein vollständig lokaler Radiowecker, der von Home Assistant (HA) konfiguriert wird, aber komplett unabhängig von HA weckt. Er soll mehr können als der normale Wecker, den man über die HA Companion App stellen kann: Radiostream mit Ausfallerkennung, lokale Fallbacks, Nachwecker und volle HA-Anbindung per MQTT.

Bitte lege dafür ein neues privates GitHub-Repo "ha-extended-alarm-clock" an und erkläre mir jeden Git-/GitHub-Schritt kurz, ich kenne mich mit Git kaum aus. Package-Name: de.alaze.haextendedalarmclock

## Zielplattform
- Android 11 (API 30) als Mindestversion, generisch für Android-Geräte ohne Google-Dienste
- Erstes Zielgerät: Amazon Echo Show 5 (1. Gen, "checkers") mit LineageOS 18.1. Kein Play Store, kein Root, Installation nur per APK/ADB. Hängt dauerhaft am Netzteil, WLAN.
- Auf dem Gerät läuft dauerhaft eine andere App als Dashboard/Launcher (View Assist Companion App). Die darf NICHT angefasst oder ersetzt werden. Unsere App legt sich nur beim Klingeln kurz darüber und gibt danach den Bildschirm sofort wieder frei.
- ADB über Netzwerk ist aktiv (192.168.42.54:5555); HA kann darüber Shell-Befehle schicken (Integration "Android Debug Bridge", Service androidtv.adb_command, Ausgabe im Attribut adb_response).

## Grundprinzip
Die App ist die einzige Instanz, die weckt. HA konfiguriert sie und bekommt Status und Ereignisse zurück. Fällt HA, MQTT, das Netzwerk oder der Radiostream aus, weckt die App trotzdem zuverlässig mit der zuletzt gespeicherten Konfiguration. Lieber zu laut als gar nicht.

## Wecklogik
1. Termine:
   - Wiederkehrender Wecker: Uhrzeit + Wochentage (ISO 1=Mo … 7=So) + an/aus
   - Einmaliger Wecker: Datum + Uhrzeit, wird nach dem Auslösen automatisch verbraucht
   - Ausnahmedaten (Feiertage, Urlaub), an denen der wiederkehrende Wecker nicht klingelt. HA schickt sie regelmäßig für die nächsten ca. 60 Tage, die App speichert sie und nutzt sie auch, wenn HA danach ausfällt.
   - Nächsten Termin aussetzen (einmalig), auch wieder zurücknehmbar

2. Ablauf beim Klingeln:
   a) Bildschirm an, Vollbild-Activity über allem (showWhenLocked, turnScreenOn) mit großer Uhrzeit, großem STOPP- und SNOOZE-Button. Sonst hat die App keine Oberfläche außer einer kleinen Info-Activity (siehe unten).
   b) Radio: Internet-Stream über Media3/ExoPlayer, AudioAttributes USAGE_ALARM. Default-URL: https://wdr-wdr4-live.icecastssl.wdr.de/wdr/wdr4/live/mp3/128/stream.mp3 (konfigurierbar). Startet leise (Default 15 %) und blendet über ca. 100 Sekunden auf die Ziellautstärke hoch.
   c) Stream-Überwachung (der Kern der App): Kommt nicht innerhalb von 15 Sekunden echte Wiedergabe zustande, bricht der Stream später ab oder hängt er länger als 10 Sekunden im Buffering, dann sofort auf den lokalen Weckton umschalten. "Player meldet playing" reicht nicht als Beweis, prüfe, dass die Wiedergabeposition tatsächlich fortschreitet.
   d) Lokaler Weckton: eingebaute Datei in res/raw, optional eigener Pfad auf dem Gerät, Fallback-Kette: eigener Ton → eingebauter Ton → System-Alarmton. ALARM-Stream, hohe Lautstärke, Schleife.
   e) Eskalation: Nach X Minuten (Default 10) ohne STOPP/SNOOZE auf den lokalen Weckton mit maximaler Alarmlautstärke wechseln, auch wenn das Radio läuft.
   f) Auto-Ende: Nach Y Minuten ohne Reaktion (Default 45) aufhören.
   g) Nachwecker: Endete der Weckvorgang ohne STOPP (Auto-Ende) und kam kein AWAKE, nach Z Minuten (Default 30, ab der ursprünglichen Weckzeit) noch einmal mit dem lokalen Weckton klingeln. STOPP oder AWAKE entschärfen den Nachwecker für diesen Tag.
3. SNOOZE: Klingeln beenden, nach N Minuten (Default 9) erneut. Entschärft den Nachwecker NICHT.
4. AWAKE: Externes Signal "Nutzer ist nachweislich wach" (z. B. Anwesenheitssensor im Bad). Beendet laufendes Klingeln wie STOPP und entschärft Nachwecker und offene Snoozes für heute.

## Home-Assistant-Anbindung per MQTT (Hauptweg)
- Verbindung zum vorhandenen Mosquitto-Broker; Host, Port, Benutzer, Passwort, Client-ID, Topic-Präfix (Default "ha_extended_alarm_clock/<geraetename>") und Gerätename (z. B. "Nachttisch-Wecker") per ADB-Befehl SET_MQTT setzen. Passwort nie im Status ausgeben. TLS optional, Default aus.
- WICHTIG: Das Wecken darf nie von MQTT abhängen. Fehler nur loggen, im Hintergrund mit Backoff neu verbinden.
- Verfügbarkeit: Last Will ".../availability" = "offline", nach Connect "online" (retained). Zusätzlich alle 60 s ein Heartbeat.
- Home Assistant MQTT Discovery, ein Gerät mit Name, Modell "HA Extended Alarm Clock", sw_version. Entitäten:
  - binary_sensor: Online, Klingelt
  - sensor: Nächster Wecker (timestamp), Art nächster Wecker (weekly/once/snooze/nachwecker), Quelle (radio/tone/none), Letzter Weckvorgang (Ergebnis + Zeitstempel als Attribute), Letzter Heartbeat (timestamp)
  - switch: Wiederkehrender Wecker aktiv, Nächsten Termin aussetzen
  - text: Weckzeit (HH:MM, Regex-validiert), Wochentage (z. B. "1,2,3,4,5"), Einmaliger Wecker (ISO-Datum+Zeit, leer = keiner), Stream-URL
  - number: Ziellautstärke (0–100 %), Nachwecker-Versatz (Minuten), Snooze-Dauer (Minuten)
  - button: Stopp, Snooze, Wach (AWAKE), Test in 10 s, Test Stream-Ausfall
  - event: Weckereignisse (alarm_started, stream_ok, stream_failed_fallback, escalated, snoozed, stopped, awake, auto_end, nachwecker_started)
- Ausnahmedaten per Command-Topic ".../exceptions/set" als JSON-Liste
- Zustände retained, bei jeder Änderung aktualisieren. Command-Topics nie retained auswerten: Alte Befehle wie Stopp oder Test dürfen beim Reconnect nicht erneut ausgeführt werden. Konfiguration idempotent.
- MQTT-Client: schlanke, gepflegte Library (HiveMQ MQTT Client oder Eclipse Paho), in einem Foreground Service mit dezenter, dauerhafter Benachrichtigung.

## Steuerung per ADB (Notfall-/Debug-Weg, muss vollständig funktionieren)
Explizite Broadcasts an die App-Komponente. Antwort über setResultData, sodass `am broadcast` sie direkt ausgibt, als kompaktes JSON mit "ok" bzw. "error". Alle Befehle idempotent.
Befehle: SET_WEEKLY, SET_ONCE, CLEAR_ONCE, SET_EXCEPTIONS, SKIP_NEXT, UNSKIP, SET_OPTIONS (Stream-URL, Lautstärken, Fade-Dauer, Eskalation, Auto-Ende, Nachwecker-Versatz, Snooze-Dauer, eigener Weckton), SET_MQTT, STOP, SNOOZE, AWAKE, TEST (optional mit "stream_fail"), STATUS.
STATUS liefert u. a. nächsten Termin (ISO mit Zeitzone), Art, Skip, Klingelt + Quelle, letzten Weckvorgang mit Ergebnis, MQTT-Verbindungsstatus, App-Version.

## Technik und Zuverlässigkeit
- Kotlin, Gradle mit Wrapper, minSdk 30, targetSdk 30, sonst keine unnötigen Libraries
- AlarmManager.setAlarmClock() (exakt, Doze-fest). Immer nur der nächste Termin eingeplant. Neu berechnen nach jedem Befehl, nach dem Klingeln, bei BOOT_COMPLETED, LOCKED_BOOT_COMPLETED, MY_PACKAGE_REPLACED, TIME_SET, TIMEZONE_CHANGED, DATE_CHANGED. Systemzeitzone, Sommer-/Winterzeit korrekt.
- Bei App-Start und jedem MQTT-Connect prüfen, ob der nächste Termin wirklich beim AlarmManager eingeplant ist, sonst neu einplanen
- Zustand in device-protected storage (Direct Boot), damit nach Stromausfall und Neustart sofort alles wieder geplant ist
- Während des Klingelns: Foreground Service, Wakelock, WiFi-Lock. Alarm-Lautstärke setzen und danach den vorherigen Wert wiederherstellen.
- Logcat-Tag "HAExtAlarm"
- Kleine Info-Activity (per `am start` aufrufbar): Zustand, nächster Termin, letzter Weckvorgang, MQTT-Status
- Unit-Tests für die komplette Terminberechnung: Wochentage, Ausnahmedaten, Einmalwecker vs. wiederkehrend am selben Tag, Aussetzen, Snooze, Nachwecker inkl. Entschärfung, Zeitumstellung März/Oktober, Termin heute schon vorbei
- Tests für die Stream-Überwachung mit simuliertem Player: startet nicht, bricht ab, hängt im Buffering
- GitHub Actions: Build bei jedem Push (APK als Artefakt), bei Tag v* ein Release mit APK. Immer mit demselben Keystore signiert (GitHub-Secret), damit `adb install -r` Updates drüberspielen kann. Die einmalige Einrichtung genau erklären.

## Doku (README auf Deutsch)
- Installation per ADB inkl. aller nötigen Freigaben per adb-Befehl
- MQTT-Einrichtung und Übersicht aller Entitäten
- Vollständige ADB-Befehlsreferenz mit kopierfertigen `am broadcast`-Zeilen
- Beispiel-Automationen für HA: "Bad-Sensor → Button Wach", "Arbeitstag-Kalender → Ausnahmen der nächsten 60 Tage senden", "App offline oder kein nächster Wecker am Vorabend → Push aufs Handy"
- Hinweis, dass "Beenden erzwingen" geplante Alarme löscht, und wie man das erkennt
- Testanleitung: TEST normal, TEST mit Stream-Ausfall, Neustart-Test, Nachwecker-Test, Ausnahmedatum-Test

Bitte arbeite schrittweise: zuerst Architektur, Zustandsmodell, MQTT-Topics und ADB-Schnittstelle vorschlagen und auf mein OK warten, dann bauen, dann Tests laufen lassen, dann GitHub einrichten.
