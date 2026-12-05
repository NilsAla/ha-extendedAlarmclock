# HA Extended Alarm Clock

Ein vollständig lokaler, ausfallsicherer Android-Radiowecker (`de.alaze.haextendedalarmclock`) für den **Amazon Echo Show 5 (1. Gen, LineageOS 18.1, Android 11, ohne Google-Dienste)** mit vollständiger Home-Assistant-Anbindung per **MQTT Discovery** und vollständiger Notfall-/Debug-Steuerung per **ADB**.

## Grundprinzip

Die App ist die **alleinige Instanz**, die weckt. Home Assistant konfiguriert Zeiten, Wochentage, Feiertags-Ausnahmen und Optionen und erhält Live-Status sowie Weckereignisse zurück. Fällt Home Assistant, Mosquitto, das WLAN oder der Radiostream aus, weckt die App trotzdem absolut zuverlässig mit der zuletzt gespeicherten Konfiguration (**Direct Boot / Device-Protected Storage**) — *lieber zu laut als gar nicht*.

Die auf dem Echo Show 5 laufende **View Assist Companion App** wird nicht ersetzt oder angefasst: Unsere App legt sich ausschließlich beim Klingeln im Vollbild darüber (`showWhenLocked`, `turnScreenOn`) und gibt den Bildschirm nach `STOPP`, `SNOOZE`, `AWAKE` oder `Auto-Ende` sofort wieder frei.

### Wichtige Defaults & Wecklogik
- **Radiostream**: Media3/ExoPlayer auf `USAGE_ALARM`, Default WDR 4 (`https://wdr-wdr4-live.icecastssl.wdr.de/wdr/wdr4/live/mp3/128/stream.mp3`), sanftes Einblenden von **15 %** auf **70 %** über **100 Sekunden**.
- **Stream-Überwachung (Watchdog)**: Prüft echten Fortschritt der Wiedergabeposition (`currentPositionMs`), nicht bloß „playing“. Startet der Stream nicht innerhalb von **15 s**, bricht er ab oder hängt länger als **10 s** im Buffering/Stillstand → sofortiger Wechsel auf den lokalen Weckton.
- **Lokale Fallback-Kette**: Eigener gewählter Weckton (über App-Auswahl oder ADB-Pfad) → eingebauter Ton (`res/raw/fallback_alarm.wav`) → System-Alarmton.
- **Eskalation**: Nach **10 Minuten** ohne Reaktion → lokaler Weckton mit **100 % Alarmlautstärke**.
- **Auto-Ende**: Nach **15 Minuten** ohne Reaktion wird das Klingeln beendet.
- **Nachwecker**: Endete ein Weckvorgang ohne `STOPP` und ohne `AWAKE` (Auto-Ende), klingelt **30 Minuten ab ursprünglicher Weckzeit** (Sicherheitsabstand mindestens +1 Min nach Auto-Ende) erneut direkt der lokale Weckton. `STOPP` oder `AWAKE` entschärfen den Nachwecker für diesen Tag.
- **Snooze**: Standardmäßig **9 Minuten**; entschärft den Nachwecker **nicht**.
- **Einmaliger + Wiederkehrender Wecker am selben Tag**: Beide lösen nacheinander zu ihrer jeweiligen Uhrzeit aus. Ausnahmedaten gelten nur für den wiederkehrenden Wecker.

---

## 1. Git & GitHub Schritt-für-Schritt einrichten (für Einsteiger)

Da die App automatisch bei jedem Push über **GitHub Actions** getestet und als signiertes `.apk` gebaut wird, brauchst du kein Android Studio auf deinem PC.

### Schritt 1: Privates Repository auf GitHub anlegen
1. Öffne [https://github.com/new](https://github.com/new) und melde dich an.
2. **Repository name**: `ha-extended-alarm-clock`
3. Sichtbarkeit auf **Private** stellen.
4. **Wichtig**: Alle Haken darunter (*Add a README*, *.gitignore*, *license*) **ausgeschaltet lassen**, damit das Repo komplett leer startet.
5. Auf **Create repository** klicken.

### Schritt 2: Code auf deinen Rechner laden und zu GitHub hochladen
Lade den Projektordner herunter (oder öffne ihn im Terminal) und führe diese Befehle im Projektordner aus:

```bash
# 1. Prüfen, ob Git schon initialisiert ist (falls noch kein .git Ordner existiert):
git init -b main

# 2. Einmalig deinen Namen & deine E-Mail für Git-Commits setzen (falls noch nicht geschehen):
git config user.name "Dein Name"
git config user.email "deine@email.de"

# 3. Alle Dateien vormerken ("stagen") und als ersten Stand speichern ("commit"):
git add .
git commit -m "Initialer Aufbau HA Extended Alarm Clock"

# 4. Dein privates GitHub-Repository als Ziel ("remote") verknüpfen
#    (ersetze DEIN_GITHUB_NAME durch deinen GitHub-Benutzernamen):
git remote add origin https://github.com/DEIN_GITHUB_NAME/ha-extended-alarm-clock.git

# 5. Den Code zu GitHub hochladen ("push"):
git push -u origin main
```
*Hinweis beim ersten `git push`*: GitHub verlangt bei HTTPS statt deines normalen Passworts ein **Personal Access Token** (auf GitHub unter *Settings → Developer settings → Personal access tokens → Tokens (classic)* mit Haken `repo` und `workflow` erzeugen) oder das Tool `gh auth login`.

### Schritt 3: Einmaligen Signier-Keystore erzeugen (damit Updates per `adb install -r` funktionieren)
Android erlaubt Updates über eine bestehende App nur, wenn alte und neue APK mit **demselben Schlüssel (Keystore)** signiert wurden. Den Keystore erzeugst du **einmalig** auf deinem PC (dazu brauchst du `keytool`, enthalten in jedem Java/JDK — oder in WSL/Linux `sudo apt install openjdk-17-jre-headless`):

```bash
keytool -genkeypair -v \
  -keystore ha-alarm-release.jks \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias ha_alarm_key
```
Vergib ein sicheres Passwort (am einfachsten für Keystore und Key identisch) und beantworte die kurzen Fragen. **Bewahre die Datei `ha-alarm-release.jks` sicher auf (z. B. im Passwortmanager) und lade sie NIEMALS direkt ins Git-Repo!**

Wandle den Keystore anschließend in Base64-Text um:
- **Linux / macOS**: `base64 -w 0 ha-alarm-release.jks`
- **Windows (PowerShell)**: `[Convert]::ToBase64String([IO.File]::ReadAllBytes("ha-alarm-release.jks")) | Set-Clipboard`

### Schritt 4: GitHub Secrets eintragen
Gehe in deinem GitHub-Repo auf **Settings → Secrets and variables → Actions → New repository secret** und lege diese 4 Secrets an:

| Secret-Name | Inhalt |
|---|---|
| `KEYSTORE_BASE64` | Der kopierte Base64-Text deiner `ha-alarm-release.jks` |
| `KEYSTORE_PASSWORD` | Dein vergebenes Keystore-Passwort |
| `KEY_ALIAS` | `ha_alarm_key` |
| `KEY_PASSWORD` | Dein vergebenes Key-Passwort |

### Schritt 5: APK bauen lassen & Release erstellen
- **Bei jedem `git push`**: Unter dem Tab **Actions** siehst du den laufenden Build inkl. aller Unit-Tests. Unten bei **Artifacts** kannst du `ha-extended-alarm-clock-apk` direkt herunterladen.
- **Offizielles Release mit Versionstag `v1.0.0`**:
```bash
git tag v1.0.0
git push origin v1.0.0
```
GitHub Actions erstellt dann automatisch unter **Releases** einen Eintrag mit der signierten Datei `ha-extended-alarm-clock-1.0.0.apk`.

---

## 2. Installation per ADB auf dem Echo Show 5

Verbindung über WLAN-ADB aufbauen und APK installieren (für Updates ebenfalls `-r` verwenden — alle Einstellungen bleiben erhalten):

```bash
# 1. Mit dem Echo Show 5 verbinden
adb connect 192.168.42.54:5555

# 2. App installieren (oder aktualisieren mit -r)
adb -s 192.168.42.54:5555 install -r ha-extended-alarm-clock-1.0.0.apk

# 3. WICHTIG: Akku-Optimierung deaktivieren (Doze-Ausnahme für zuverlässigen MQTT-Dienst)
adb -s 192.168.42.54:5555 shell dumpsys deviceidle whitelist +de.alaze.haextendedalarmclock

# 4. Über anderen Apps einblenden erlauben (damit Vollbild-Wecker über View Assist aufgeht)
adb -s 192.168.42.54:5555 shell appops set de.alaze.haextendedalarmclock SYSTEM_ALERT_WINDOW allow

# 5. Hintergrundbetrieb & OTA-Installation explizit erlauben
adb -s 192.168.42.54:5555 shell appops set de.alaze.haextendedalarmclock RUN_IN_BACKGROUND allow
adb -s 192.168.42.54:5555 shell appops set de.alaze.haextendedalarmclock RUN_ANY_IN_BACKGROUND allow
adb -s 192.168.42.54:5555 shell appops set de.alaze.haextendedalarmclock REQUEST_INSTALL_PACKAGES allow

# 6. Optional: Info-Activity einmalig öffnen (Status, Weckton-Auswahl & OTA-Updates)
adb -s 192.168.42.54:5555 shell am start -n de.alaze.haextendedalarmclock/.ui.InfoActivity
```

### OTA-Updates (ohne PC / ohne ADB-Kabel)
Die App kann Updates direkt über **GitHub Releases** (Tag `v*`) oder eine **Direkt-URL** (z. B. `http://<HA-IP>:8123/local/ha-extended-alarm-clock.apk`) herunterladen und den Android-Installer mit einem Tipp öffnen:
- **Über GitHub Releases (privates Repo):** Einmalig ein Read-only Fine-grained Token (nur *Contents: Read*) setzen:
  ```bash
  adb -s 192.168.42.54:5555 shell am broadcast \
    -n de.alaze.haextendedalarmclock/.adb.AdbCommandReceiver \
    -a de.alaze.haextendedalarmclock.CMD \
    --es cmd SET_OTA \
    --es repo "NilsAla/ha-extendedAlarmclock" \
    --es token "github_pat_DEIN_TOKEN"
  ```
- **Oder über Home Assistant `/config/www/` (ganz ohne GitHub-Token):**
  ```bash
  adb -s 192.168.42.54:5555 shell am broadcast \
    -n de.alaze.haextendedalarmclock/.adb.AdbCommandReceiver \
    -a de.alaze.haextendedalarmclock.CMD \
    --es cmd SET_OTA \
    --es url "http://192.168.42.10:8123/local/ha-extended-alarm-clock.apk"
  ```
- **Auslösen:** Entweder in der **Info-Activity** (*Nach Update suchen* → *Herunterladen & installieren*), über den Home-Assistant-Button **„Update installieren“** oder per ADB (`--es cmd OTA_UPDATE`). *(Voraussetzung für Updates ohne Datenverlust: die einmalige Keystore-Einrichtung in den GitHub Secrets.)*

Logcat live mitlesen (Tag `HAExtAlarm`):
```bash
adb -s 192.168.42.54:5555 logcat -s HAExtAlarm
```

---

## 3. Eigenen lokalen Weckton wählen (Fallback & Eskalation)

Du hast zwei Wege, einen eigenen Weckton für Stream-Ausfall, Eskalation und Nachwecker festzulegen:
1. **Direkt in der App (empfohlen)**: Info-Ansicht öffnen (`am start -n de.alaze.haextendedalarmclock/.ui.InfoActivity`), auf **„Audiodatei wählen“** tippen, beliebige MP3/OGG/WAV auswählen und per **„Probehören“** testen. Die App kopiert die Datei automatisch in ihren **Direct-Boot-Speicher**, sodass sie auch nach einem Stromausfall vor Entsperrung funktioniert.
2. **Per ADB**: Audiodatei aufs Gerät kopieren (z. B. `adb push mein_ton.mp3 /sdcard/Music/mein_ton.mp3`) und via `SET_OPTIONS --es custom_tone_path /sdcard/Music/mein_ton.mp3` setzen.

---

## 4. MQTT-Einrichtung & Home-Assistant-Entitäten

Einmalig per ADB den vorhandenen Mosquitto-Broker setzen (das Passwort wird **niemals** in Statusantworten oder Logcat ausgegeben):

```bash
adb -s 192.168.42.54:5555 shell am broadcast \
  -n de.alaze.haextendedalarmclock/.adb.AdbCommandReceiver \
  -a de.alaze.haextendedalarmclock.CMD \
  --es cmd SET_MQTT \
  --es host "192.168.42.10" \
  --ei port 1883 \
  --es user "mqtt_user" \
  --es pass "DEIN_PASSWORT" \
  --es device_name "Nachttisch-Wecker" \
  --ez tls false
```
Optional können `--es client_id "..."` und `--es prefix "ha_extended_alarm_clock/nachttisch_wecker"` angegeben werden.

### Automatisch erkannte Home-Assistant-Entitäten (MQTT Discovery)
Standard-Präfix `<prefix>` = `ha_extended_alarm_clock/<geraete_slug>` (z. B. `ha_extended_alarm_clock/nachttisch_wecker`).

| Plattform | Entität | Funktion / Werte |
|---|---|---|
| `binary_sensor` | **Online** | `online` / `offline` via LWT (`<prefix>/availability`) |
| `binary_sensor` | **Klingelt** | `ON` / `OFF` |
| `sensor` | **Nächster Wecker** | ISO-Zeitstempel (`device_class: timestamp`) oder `None` |
| `sensor` | **Art nächster Wecker** | `weekly`, `once`, `snooze`, `nachwecker`, `none` |
| `sensor` | **Quelle** | `radio`, `tone`, `none` |
| `sensor` | **Letzter Weckvorgang** | Ergebnis (`stopped`, `awake`, `auto_end`, `snoozed`) + Attribute (`timestamp`, `trigger_type`, `source`, `escalated`) |
| `sensor` | **Letzter Heartbeat** | ISO-Zeitstempel alle 60 s (`device_class: timestamp`) |
| `switch` | **Wiederkehrender Wecker aktiv** | `ON` / `OFF` |
| `switch` | **Nächsten Termin aussetzen** | `ON` / `OFF` (einmaliges Skip, wieder zurücknehmbar) |
| `text` | **Weckzeit** | `HH:MM` (Regex `^([01]\d\|2[0-3]):[0-5]\d$`) |
| `text` | **Wochentage** | ISO 1=Mo … 7=So, z. B. `1,2,3,4,5` |
| `text` | **Einmaliger Wecker** | `YYYY-MM-DDTHH:MM` (leer = löschen) |
| `text` | **Stream-URL** | `http://` oder `https://` |
| `number` | **Ziellautstärke** | `0–100 %` |
| `number` | **Nachwecker-Versatz** | `5–180 min` (ab ursprünglicher Weckzeit) |
| `number` | **Snooze-Dauer** | `1–60 min` |
| `button` | **Stopp** | Beendet Klingeln, entschärft Nachwecker für heute |
| `button` | **Snooze** | Schlummern (entschärft Nachwecker **nicht**) |
| `button` | **Wach** | Stoppt Klingeln + entschärft Nachwecker & Snoozes für heute |
| `button` | **Test in 10 s** | Startet normalen Testalarm in 10 s |
| `button` | **Test Stream-Ausfall** | Startet Testalarm mit erzwungenem Stream-Ausfall in 10 s |
| `event` | **Weckereignisse** | `alarm_started`, `stream_ok`, `stream_failed_fallback`, `escalated`, `snoozed`, `stopped`, `awake`, `auto_end`, `nachwecker_started` |

**Ausnahmedaten per MQTT** (Feiertage/Urlaub für die nächsten ~60 Tage):
- Topic: `<prefix>/exceptions/set` (nicht retained senden!)
- Payload: JSON-Array aus ISO-Daten, z. B. `["2026-12-25","2026-12-26","2027-01-01"]`

---

## 5. Vollständige ADB-Befehlsreferenz

Alle Befehle gehen explizit an `de.alaze.haextendedalarmclock/.adb.AdbCommandReceiver` und liefern direkt ein kompaktes JSON über `data="{...}"` zurück (in Home Assistant über `androidtv.adb_command` direkt im Attribut `adb_response` auslesbar). Alle Befehle sind idempotent.

```bash
# Abkürzung für die Beispiele unten:
ADB="adb -s 192.168.42.54:5555 shell am broadcast -n de.alaze.haextendedalarmclock/.adb.AdbCommandReceiver -a de.alaze.haextendedalarmclock.CMD"

# 1. Status abfragen
$ADB --es cmd STATUS

# 2. Wiederkehrenden Wecker setzen (Mo-Fr 06:30, aktiv)
$ADB --es cmd SET_WEEKLY --es time "06:30" --es days "1,2,3,4,5" --ez enabled true

# 3. Einmaligen Wecker setzen
$ADB --es cmd SET_ONCE --es datetime "2026-12-24T08:00"

# 4. Einmaligen Wecker löschen
$ADB --es cmd CLEAR_ONCE

# 5. Ausnahmedaten (Feiertage/Urlaub) setzen
$ADB --es cmd SET_EXCEPTIONS --es dates '["2026-12-25","2026-12-26"]'

# 6. Nächsten Termin einmalig aussetzen / wieder zurücknehmen
$ADB --es cmd SKIP_NEXT
$ADB --es cmd UNSKIP

# 7. Optionen ändern (alle Parameter optional einzeln nutzbar)
$ADB --es cmd SET_OPTIONS \
  --es stream_url "https://wdr-wdr4-live.icecastssl.wdr.de/wdr/wdr4/live/mp3/128/stream.mp3" \
  --ei fade_start 15 \
  --ei target_volume 70 \
  --ei fade_sec 100 \
  --ei escalation_min 10 \
  --ei auto_end_min 15 \
  --ei nachwecker_min 30 \
  --ei snooze_min 9 \
  --es custom_tone_path ""

# 8. MQTT konfigurieren
$ADB --es cmd SET_MQTT --es host "192.168.42.10" --ei port 1883 --es user "mqtt" --es pass "geheim" --es device_name "Nachttisch-Wecker" --ez tls false

# 9. Laufenden Alarm steuern
$ADB --es cmd STOP
$ADB --es cmd SNOOZE
$ADB --es cmd AWAKE

# 10. Testalarme (in 10 s, normal oder mit Stream-Ausfall)
$ADB --es cmd TEST
$ADB --es cmd TEST --es mode stream_fail --ei delay_sec 10
```

Beispiel-Aufruf direkt aus einer Home-Assistant-Aktion (`androidtv.adb_command`):
```yaml
action: androidtv.adb_command
target:
  entity_id: media_player.echo_show_5
data:
  command: >-
    am broadcast -n de.alaze.haextendedalarmclock/.adb.AdbCommandReceiver
    -a de.alaze.haextendedalarmclock.CMD --es cmd STATUS
```

---

## 6. Beispiel-Automationen für Home Assistant

*(Entitäts-IDs ggf. an deinen gewählten Gerätenamen anpassen, hier `nachttisch_wecker`.)*

### A) Bad-Sensor → Button „Wach“ (AWAKE)
Entschärft Nachwecker & offene Snoozes, sobald morgens Präsenz im Bad erkannt wird:
```yaml
alias: "Wecker: Bad-Präsenz meldet Wach (AWAKE)"
trigger:
  - platform: state
    entity_id: binary_sensor.bad_praesenz
    to: "on"
condition:
  - condition: time
    after: "05:00:00"
    before: "11:00:00"
action:
  - action: button.press
    target:
      entity_id: button.nachttisch_wecker_wach
mode: single
```

### B) Arbeitstag- / Feiertags-Kalender → Ausnahmen der nächsten 60 Tage senden
Sendet täglich um 03:15 Uhr (und bei HA-Start) alle Feiertage/Urlaubstage der nächsten 60 Tage als JSON-Liste an die App:
```yaml
alias: "Wecker: Ausnahmedaten der nächsten 60 Tage synchronisieren"
trigger:
  - platform: time
    at: "03:15:00"
  - platform: homeassistant
    event: start
action:
  - action: calendar.get_events
    target:
      entity_id:
        - calendar.feiertage
        - calendar.urlaub
    data:
      duration:
        days: 60
    response_variable: cal_events
  - variables:
      exception_dates: >
        {% set ns = namespace(dates=[]) %}
        {% for cal_id, cal_data in cal_events.items() %}
          {% for ev in cal_data.events %}
            {% set start_d = as_datetime(ev.start).date() %}
            {% set end_d = as_datetime(ev.end).date() %}
            {% set days = (end_d - start_d).days %}
            {% for i in range(0, [days, 1] | max) %}
              {% set d = (start_d + timedelta(days=i)).isoformat() %}
              {% if d not in ns.dates %}
                {% set ns.dates = ns.dates + [d] %}
              {% endif %}
            {% endfor %}
          {% endfor %}
        {% endfor %}
        {{ ns.dates | sort | to_json }}
  - action: mqtt.publish
    data:
      topic: "ha_extended_alarm_clock/nachttisch_wecker/exceptions/set"
      payload: "{{ exception_dates }}"
      retain: false
mode: single
```

### C) App offline oder kein nächster Wecker am Vorabend → Push aufs Handy
Warnt dich abends um 21:00 Uhr, falls der Wecker offline ist, kein Heartbeat mehr kommt oder für morgen kein Termin geplant ist:
```yaml
alias: "Wecker: Vorabend-Prüfung (Offline oder kein Wecker)"
trigger:
  - platform: time
    at: "21:00:00"
  - platform: state
    entity_id: binary_sensor.nachttisch_wecker_online
    to: "off"
    for:
      minutes: 10
condition:
  - condition: or
    conditions:
      - condition: state
        entity_id: binary_sensor.nachttisch_wecker_online
        state: "off"
      - condition: template
        value_template: >
          {{ is_state('switch.nachttisch_wecker_wiederkehrender_wecker_aktiv', 'on')
             and states('sensor.nachttisch_wecker_nachster_wecker') in ['unknown', 'unavailable', 'None', ''] }}
action:
  - action: notify.mobile_app_dein_handy
    data:
      title: "⚠️ Nachttisch-Wecker prüfen!"
      message: >
        Online: {{ states('binary_sensor.nachttisch_wecker_online') }} |
        Nächster Wecker: {{ states('sensor.nachttisch_wecker_nachster_wecker') }} |
        Letzter Heartbeat: {{ states('sensor.nachttisch_wecker_letzter_heartbeat') }}
mode: single
```

---

## 7. Wichtiger Hinweis: „Beenden erzwingen“ (Force Stop)

Android löscht bei **Einstellungen → Apps → Beenden erzwingen (`am force-stop`)** konsequent **alle** geplanten `AlarmManager`-Termine einer App und blockiert Broadcast-Receiver (inkl. `BOOT_COMPLETED`), bis die App einmalig wieder manuell gestartet wird.

**So erkennst du ein Force-Stop sofort:**
1. In Home Assistant wechselt `binary_sensor.<geraet>_online` über den MQTT Last Will innerhalb von ca. 45–60 s auf **Aus (Offline)** und `sensor.<geraet>_letzter_heartbeat` bleibt stehen.
2. Per ADB-Abfrage (`STATUS`) zeigt das Feld `"alarm_scheduled_in_system": false` an, sobald die App wieder angesprochen wird — und der automatische Self-Check bei App-Start oder MQTT-Reconnect plant den nächsten Termin direkt wieder im `AlarmManager` ein.
3. Vermeide daher `am force-stop`; nutze für Neustarts stattdessen einen normalen Geräte-Reboot (`adb reboot`).

---

## 8. Testanleitung (Checkliste vor dem ersten Einsatz)

1. **TEST normal (Radio + Fade-In + Vollbild-Overlay)**:
   - In HA auf **„Test in 10 s“** drücken (oder ADB `TEST`).
   - Nach 10 s schaltet sich der Bildschirm an, die Vollbild-Uhr legt sich über View Assist, WDR 4 blendet ab 15 % hoch, in HA erscheinen nacheinander die Events `alarm_started` → `stream_ok`.
   - Auf **STOPP** tippen → Ton aus, Alarmlautstärke wiederhergestellt, View Assist sofort wieder sichtbar, Event `stopped`.
2. **TEST Stream-Ausfall (Watchdog + Fallback-Kette)**:
   - In HA auf **„Test Stream-Ausfall“** drücken (oder ADB `TEST --es mode stream_fail`).
   - Nach kurzem Verbindungsversuch greift der Watchdog, schaltet sofort auf deinen lokalen Weckton um und sendet das Event `stream_failed_fallback`.
3. **Neustart-Test (Direct Boot nach Stromausfall)**:
   - Einen Wecker 3 Minuten in der Zukunft stellen (`SET_ONCE`), dann `adb -s 192.168.42.54:5555 reboot`.
   - Gerät **nicht** entsperren. Prüfen: Nach dem Hochfahren plant `LOCKED_BOOT_COMPLETED` den Wecker direkt neu ein und er klingelt pünktlich über dem Sperrbildschirm.
4. **Nachwecker-Test**:
   - Kurzzeitig Optionen senken: `SET_OPTIONS --ei auto_end_min 1 --ei nachwecker_min 2` und einen echten Einmalwecker in 1 Minute setzen (`SET_ONCE`).
   - Nicht auf STOPP drücken → nach 1 Minute erfolgt `auto_end`, 1 Minute später startet automatisch der **Nachwecker** mit lokalem Weckton (`nachwecker_started`).
   - Danach Standardwerte wiederherstellen (`--ei auto_end_min 15 --ei nachwecker_min 30`).
5. **Ausnahmedatum-Test**:
   - Wiederkehrenden Wecker für heute/morgen aktivieren, das entsprechende Datum per `SET_EXCEPTIONS` (oder MQTT `.../exceptions/set`) senden und per `STATUS` prüfen, dass `next_alarm_iso` sauber auf den nächsten gültigen Tag springt.
