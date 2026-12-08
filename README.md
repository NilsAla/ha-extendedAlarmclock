# HA Extended Alarm Clock

Ein vollständig lokaler, ausfallsicherer Android-Radiowecker (`de.alaze.haextendedalarmclock`) für den **Amazon Echo Show 5 (1. Gen, LineageOS 18.1, Android 11, ohne Google-Dienste)** — mit **lokalem Web-Interface**, **Home-Assistant-Integration per MQTT Discovery**, **OTA-Updates** und vollständiger **ADB-Schnittstelle**.

---

## Überblick & Architektur

Die App ist die **alleinige Instanz**, die weckt. Home Assistant und das lokale Web-Interface konfigurieren Weckzeiten, Wochentage, Ausnahmedaten und Optionen und erhalten Live-Status sowie Weckereignisse zurück. Fällt Home Assistant, der MQTT-Broker, das WLAN oder der Radiostream aus, weckt die App trotzdem zuverlässig mit der zuletzt gespeicherten Konfiguration (**Direct Boot / Device-Protected Storage**) — *lieber zu laut als gar nicht*.

Die auf dem Echo Show 5 laufende **View Assist Companion App** bleibt vollständig unberührt: `HA Extended Alarm Clock` legt sich ausschließlich beim Klingeln im Vollbild darüber (`showWhenLocked`, `turnScreenOn`, ohne Heads-up-Banner) und gibt den Bildschirm nach **STOPP**, **SNOOZE**, **Wach (AWAKE)** oder **Auto-Ende** sofort wieder frei.

---

## Features

- **Ausfallsicherer Radiowecker (`USAGE_ALARM`)**:
  - Internetradio via Media3/ExoPlayer (Default: WDR 4), sanftes Einblenden von **15 % → 70 %** über **100 Sekunden**.
  - **Stream-Watchdog**: Prüft echten Fortschritt der Wiedergabeposition (`currentPositionMs`). Startet der Stream nicht binnen **15 s**, bricht ab oder hängt länger als **10 s** → sofortiger Wechsel auf den lokalen Weckton.
  - **3-stufige Fallback-Kette**: Eigene lokale Audiodatei (Direct-Boot-sicher kopiert) → eingebauter Standardton → System-Alarmton.
  - **Eskalation & Auto-Ende**: Nach **10 Min** ohne Reaktion → lokaler Weckton auf **100 %**; nach **15 Min** automatisches Ende.
  - **Nachwecker**: Endete ein Weckvorgang ohne `STOPP` und ohne `AWAKE`, klingelt **30 Min ab Original-Weckzeit** (mind. +1 Min nach Auto-Ende) erneut der lokale Weckton. `STOPP` und `AWAKE` entschärfen ihn für den Tag; `SNOOZE` (Default **9 Min**) entschärft ihn **nicht**.
  - **Flexibler Zeitplan**: Wiederkehrender Wochenplan (mit Ausnahmedaten für Urlaub/Feiertage und „Nächsten Termin aussetzen“) + paralleler Einmalwecker (am selben Tag lösen beide nacheinander aus), sommer-/winterzeitsicher (`ZonedDateTime`).
- **Lokales Web-Interface (`http://<ECHO-IP>:8080`)**:
  - Live-Status, Schnellaktionen (Test, Stream-Fail-Test, Stopp, Snooze, Wach, Aussetzen) und komfortable Konfiguration von **MQTT**, **Weckern**, **Ausnahmen**, **Audio-Optionen** und **OTA-Updates** direkt im Browser — ganz ohne ADB-Befehle.
  - Läuft komplett offline im lokalen WLAN, geschützt durch ein frei wählbares lokales Passwort (PBKDF2-HMAC-SHA256 + Zufalls-Salt, In-Memory-Session-Token, Login-Ratenbegrenzung).
- **Home Assistant MQTT Discovery (24 Entitäten)**:
  - Automatische Geräte-Erkennung über Eclipse Paho `mqttv3` mit LWT-Verfügbarkeit, 60-s-Heartbeat, exponentiellem Reconnect-Backoff und striktem Schutz gegen retained Command-Nachrichten.
- **OTA-App-Updates**:
  - Direkter Update-Check & Download über **GitHub Releases** (öffentliche oder private Repos per Read-only-Token) oder eine **direkte APK-URL** — auslösbar im Web-Interface, direkt am Echo Show 5, per Home-Assistant-Button oder per ADB.
- **Direct Boot & Selbstprüfung**:
  - Alle Einstellungen und der eigene Weckton liegen im `DeviceProtectedStorage`. Nach Stromausfall/Reboot plant `LOCKED_BOOT_COMPLETED` den nächsten Alarm direkt neu ein — noch vor der Entsperrung. Zusätzlich prüft die App bei Start und MQTT-Connect selbstständig, ob Androids `AlarmManager` den nächsten Termin wirklich hält.

---

## 1. Installation auf dem Echo Show 5

### Schritt 1: Signierte APK herunterladen
Lade unter **Releases** auf GitHub die aktuelle signierte Datei `ha-extended-alarm-clock-<version>.apk` herunter (z. B. `v1.1.0`).

### Schritt 2: Einmalige Installation & Rechte per ADB
Verbinde deinen Rechner über WLAN-ADB mit dem Echo Show 5 (IP ggf. anpassen) und führe diese Befehle einmalig aus:

```bash
# 1. Mit dem Echo Show 5 verbinden
adb connect 192.168.42.54:5555

# 2. App installieren (für spätere Updates ebenfalls -r verwenden – Daten bleiben erhalten)
adb -s 192.168.42.54:5555 install -r ha-extended-alarm-clock-1.1.0.apk

# 3. Akku-Optimierung deaktivieren (Doze-Ausnahme für zuverlässigen Hintergrunddienst)
adb -s 192.168.42.54:5555 shell dumpsys deviceidle whitelist +de.alaze.haextendedalarmclock

# 4. Vollbild-Wecker über View Assist erlauben
adb -s 192.168.42.54:5555 shell appops set de.alaze.haextendedalarmclock SYSTEM_ALERT_WINDOW allow

# 5. Hintergrundbetrieb & OTA-Installationen erlauben
adb -s 192.168.42.54:5555 shell appops set de.alaze.haextendedalarmclock RUN_IN_BACKGROUND allow
adb -s 192.168.42.54:5555 shell appops set de.alaze.haextendedalarmclock RUN_ANY_IN_BACKGROUND allow
adb -s 192.168.42.54:5555 shell appops set de.alaze.haextendedalarmclock REQUEST_INSTALL_PACKAGES allow

# 6. App einmalig öffnen (startet Hintergrunddienst & zeigt die lokale Web-Adresse an)
adb -s 192.168.42.54:5555 shell am start -n de.alaze.haextendedalarmclock/.ui.InfoActivity
```

### Schritt 3: Ersteinrichtung bequem im Browser
1. Öffne im Browser auf deinem PC oder Smartphone **`http://192.168.42.54:8080`** (die genaue URL steht auch unten in der App-Ansicht auf dem Echo Show 5).
2. Lege beim ersten Aufruf dein lokales Web-Passwort fest (mind. 4 Zeichen).
3. Trage im Reiter **MQTT / Home Assistant** deinen Mosquitto-Broker ein und klicke auf **MQTT speichern & verbinden** — alle 24 Home-Assistant-Entitäten erscheinen sofort automatisch.
4. Optional im Reiter **OTA-Update** dein GitHub-Repo (und bei privatem Repo ein Read-only-Token) hinterlegen, damit künftige Updates ganz ohne Kabel/ADB laufen.

> **Web-Passwort vergessen?** Öffne die App direkt am Echo Show 5 und tippe auf **„Web-Passwort zurücksetzen“** — oder führe per ADB `$ADB --es cmd RESET_WEB_PASS` aus.

---

## 2. Eigenen lokalen Weckton wählen

Für Stream-Ausfall, Eskalation und Nachwecker kannst du jederzeit einen eigenen Ton festlegen:
1. **Direkt auf dem Echo Show 5 (empfohlen)**: Info-Ansicht öffnen → **„Audiodatei wählen“** → MP3/OGG/WAV auswählen → **„Probehören“**. Die App kopiert die Datei automatisch in ihren Direct-Boot-Speicher.
2. **Per ADB**: Datei aufs Gerät kopieren (`adb push ton.mp3 /sdcard/Music/ton.mp3`) und via `SET_OPTIONS --es custom_tone_path /sdcard/Music/ton.mp3` setzen.

---

## 3. OTA-Updates & GitHub Releases

### Neues Release auf GitHub bauen (1-Klick-Workflow)
Du brauchst lokal kein Android Studio und keine Git-Tag-Befehle:
1. Auf GitHub im Repository auf **Actions** → **Android Build, Tests & Release** → **Run workflow** klicken.
2. Im Feld **`release_tag`** die gewünschte Version eintragen (z. B. `v1.1.0` oder `v1.2.0`) und starten.
3. GitHub führt alle Unit-Tests aus, baut die signierte Release-APK und veröffentlicht automatisch das fertige **GitHub Release** mit angehängter `.apk`.

*(Alternativ löst auch ein klassischer Git-Tag-Push `git tag v1.2.0 && git push origin v1.2.0` denselben Release-Build aus.)*

### Update auf dem Echo Show 5 einspielen
- **Im Web-Interface**: Reiter **OTA-Update** → **Nach Update suchen** → **Herunterladen & installieren** (anschließend einmal auf dem Echo Show 5 bestätigen).
- **Direkt auf dem Echo Show 5**: In der App auf **„Nach Update suchen“** → **„Herunterladen & installieren“** tippen.
- **In Home Assistant**: Button **„Update installieren“** drücken.
- **Privates GitHub-Repo**: Einmalig ein **Fine-grained Personal Access Token** mit ausschließlich **Contents: Read-only** für das Repo erstellen und im Web-Interface (Reiter *OTA-Update*) oder per ADB (`SET_OTA`) hinterlegen. Alternativ funktioniert auch eine lokale Direkt-URL (z. B. `http://<HA-IP>:8123/local/ha-extended-alarm-clock.apk`) komplett ohne Token.

---

## 4. Home Assistant MQTT Discovery (24 Entitäten)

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
| `sensor` | **Ausnahmen-Anzahl** | Anzahl aktiver Ausnahmedaten (`entity_category: diagnostic`) |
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
| `button` | **Update installieren** | Prüft GitHub-Release / Direkt-URL und startet OTA-Installer |
| `event` | **Weckereignisse** | `alarm_started`, `stream_ok`, `stream_failed_fallback`, `escalated`, `snoozed`, `stopped`, `awake`, `auto_end`, `nachwecker_started` |

**Ausnahmedaten per MQTT** (Feiertage/Urlaub für die nächsten ~60 Tage):
- Topic: `<prefix>/exceptions/set` (**nicht** retained senden!)
- Payload: JSON-Array aus ISO-Daten, z. B. `["2026-12-25","2026-12-26","2027-01-01"]`

---

## 5. Vollständige ADB-Befehlsreferenz (Fallback & Debug)

Alle Befehle gehen explizit an `de.alaze.haextendedalarmclock/.adb.AdbCommandReceiver` und liefern kompaktes JSON via `setResultData()` zurück (in Home Assistant über `androidtv.adb_command` direkt im Attribut `adb_response` nutzbar).

```bash
# Abkürzung für die Beispiele:
ADB="adb -s 192.168.42.54:5555 shell am broadcast -n de.alaze.haextendedalarmclock/.adb.AdbCommandReceiver -a de.alaze.haextendedalarmclock.CMD"

# Status inkl. Web-URL, MQTT & AlarmManager-Check abfragen
$ADB --es cmd STATUS

# Wiederkehrenden Wecker setzen (Mo–Fr 06:30, aktiv)
$ADB --es cmd SET_WEEKLY --es time "06:30" --es days "1,2,3,4,5" --ez enabled true

# Einmaligen Wecker setzen / löschen
$ADB --es cmd SET_ONCE --es datetime "2026-12-24T08:00"
$ADB --es cmd CLEAR_ONCE

# Ausnahmedaten (Feiertage/Urlaub) setzen
$ADB --es cmd SET_EXCEPTIONS --es dates '["2026-12-25","2026-12-26"]'

# Nächsten Termin einmalig aussetzen / zurücknehmen
$ADB --es cmd SKIP_NEXT
$ADB --es cmd UNSKIP

# Audio- & Ablauf-Optionen ändern (alle Parameter optional einzeln nutzbar)
$ADB --es cmd SET_OPTIONS \
  --es stream_url "https://wdr-wdr4-live.icecastssl.wdr.de/wdr/wdr4/live/mp3/128/stream.mp3" \
  --ei fade_start 15 --ei target_volume 70 --ei fade_sec 100 \
  --ei escalation_min 10 --ei auto_end_min 15 \
  --ei nachwecker_min 30 --ei snooze_min 9 \
  --es custom_tone_path ""

# MQTT konfigurieren (alternativ zum Web-Interface)
$ADB --es cmd SET_MQTT --es host "192.168.42.10" --ei port 1883 --es user "mqtt" --es pass "geheim" --es device_name "Nachttisch-Wecker" --ez tls false

# OTA-Quelle konfigurieren & Update starten
$ADB --es cmd SET_OTA --es repo "NilsAla/ha-extendedAlarmclock" --es token "github_pat_..."
$ADB --es cmd OTA_UPDATE --ez force false

# Laufenden Alarm steuern & Testalarme auslösen
$ADB --es cmd STOP
$ADB --es cmd SNOOZE
$ADB --es cmd AWAKE
$ADB --es cmd TEST
$ADB --es cmd TEST --es mode stream_fail --ei delay_sec 10

# Vergessenes Web-UI-Passwort zurücksetzen
$ADB --es cmd RESET_WEB_PASS
```

Live-Logs ansehen (Tag `HAExtAlarm`):
```bash
adb -s 192.168.42.54:5555 logcat -s HAExtAlarm
```

---

## 6. Beispiel-Automationen für Home Assistant

*(Entitäts-IDs ggf. an deinen Gerätenamen anpassen, hier `nachttisch_wecker`.)*

### A) Bad-Präsenz → Button „Wach“ (AWAKE)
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

### B) Feiertags- & Urlaubskalender → Ausnahmen der nächsten 60 Tage senden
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

### C) Vorabend-Prüfung (Offline oder kein Wecker aktiv)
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

Android löscht bei **Einstellungen → Apps → Beenden erzwingen (`am force-stop`)** sämtliche geplanten `AlarmManager`-Termine einer App und blockiert Broadcast-Receiver (inkl. `BOOT_COMPLETED`), bis die App einmalig wieder manuell gestartet wird.

- **Erkennung**: `binary_sensor.<geraet>_online` fällt per MQTT Last Will nach ca. 45–60 s auf **Offline** und der Heartbeat bleibt stehen.
- **Empfehlung**: Vermeide `am force-stop`; nutze für Neustarts stattdessen einen normalen Reboot (`adb reboot`).

---

## 8. Selbst bauen & Signier-Keystore (CI / GitHub Actions)

Für eigene Forks oder Neuaufsetzungen baut `.github/workflows/android-ci.yml` bei jedem Push automatisch alle Unit-Tests (`gradle testDebugUnitTest`) und die APK.

Damit Updates per `adb install -r` und OTA ohne Deinstallation funktionieren, müssen alle Builds mit demselben Keystore signiert sein:
1. Einmalig PKCS12-Keystore erzeugen (**niemals** ins Repo committen):
   ```bash
   keytool -genkeypair -v -keystore ha-alarm-release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias ha_alarm_key
   ```
2. Base64-String erzeugen (macOS: `base64 -i ha-alarm-release.jks | tr -d '\n'`, Linux: `base64 -w 0 ha-alarm-release.jks`).
3. In GitHub unter **Settings → Secrets and variables → Actions** die 4 Secrets anlegen:
   - `KEYSTORE_BASE64`
   - `KEYSTORE_PASSWORD`
   - `KEY_ALIAS` (`ha_alarm_key`)
   - `KEY_PASSWORD`

---

## 9. Test-Checkliste vor dem Alltagseinsatz

1. **Test normal**: Über Web-UI oder HA auf **„Test in 10 s“** drücken → Vollbild-Wecker legt sich über View Assist, Radio blendet ab 15 % hoch, Events `alarm_started` → `stream_ok`; **STOPP** stellt Lautstärke & View Assist sofort wieder her.
2. **Test Stream-Ausfall**: **„Test Stream-Fail“** drücken → Watchdog schaltet auf lokalen Weckton um (`stream_failed_fallback`).
3. **Neustart-Test (Direct Boot)**: Einmalwecker 3 Min in der Zukunft setzen, `adb reboot`, Gerät **nicht** entsperren → weckt pünktlich über dem Sperrbildschirm.
4. **Nachwecker-Test**: Kurzzeitig `auto_end_min=1`, `nachwecker_min=2` setzen, nicht auf STOPP drücken → nach Auto-Ende startet der Nachwecker automatisch mit lokalem Ton (`nachwecker_started`). Danach zurück auf `15` / `30`.
5. **Ausnahmen-Test**: Heutiges/morgiges Datum als Ausnahme eintragen → nächster Termin springt sauber auf den nächsten gültigen Tag.
