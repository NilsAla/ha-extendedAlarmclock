# Incident-Bericht & Forensik: Stummer Wecker am 08.12.2026 (Echo Show 5)

> **Zweck dieses Dokuments:** Wissens- und Faktenaustausch im Repository für alle beteiligten Entwickler und Agents. Alle Messwerte stammen direkt aus Home Assistant (States, History, Logbook) und Live-ADB-Diagnose auf dem Zielgerät (`192.168.42.54`) am `2026-12-08` zwischen `10:09` und `10:21 CET`.

---

## 1. Gemeldetes Problem

- **Zielgerät:** Amazon Echo Show 5 (1st Gen, Codename `checkers`, `192.168.42.54`, HA-Entität `media_player.android_tv_192_168_42_54`)
- **OS:** `LineageOS 18.1-20260624-UNOFFICIAL-checkers` (Android 11 / SDK 30, `ro.hardware.audio.primary = amazon_wrapper`)
- **Parallel laufende App:** ViewAssist Companion App (`com.msp1974.vacompanion` v0.14.1, Wake-Word `openwakeword` / `Alexa`, dauerhafter Mic-Capture)
- **Wecker-App:** `de.alaze.haextendedalarmclock` v1.0.6, MQTT-Gerät `SZ_Nachttisch-Wecker` (`ha_extended_alarm_clock/sz_nachttisch_wecker`)
- **Symptome am 08.12.2026:**
  1. 07:00-Wecker (Radio WDR 4 + Eskalation) war nicht hörbar (Aufwachen erst 07:50).
  2. 07:30-Nachwecker (lokaler Weckton ohne Stream) war ebenfalls nicht hörbar.
  3. 08:00-Testwecker war ebenfalls nicht hörbar.

---

## 2. Kernaussage (Root Cause)

**Der Wecker hat alle drei Termine exakt pünktlich ausgelöst, die Vollbild-UI geöffnet und beide Audio-Engines (`ExoPlayer` + `MediaPlayer`) bis 100 % `STREAM_ALARM` gestartet — aber der Echo-Show-5-Lautsprecher gab keinerlei Ton aus.**

### Primärursache: Bekannter LineageOS-18.1 (`checkers` / `amazon_wrapper`) + VACA Audio-HAL-Bug
1. Am **07.12.2026 um 07:00, 08:30, 08:40 und 08:51** funktionierten alle Wecker normal (hörbar, jeweils innerhalb 13–110 s manuell gestoppt/gesnoozt).
2. Am **07.12.2026 um 12:38:12.936** stürzte `/system/bin/audioserver` (PID 269) mit `SIGABRT` im `AudioFlinger::RecordThread` (`AudioIn_46`) ab:
   ```text
   12-07 12:38:12.936   269  4788 F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 4788 (AudioIn_46), pid 269 (audioserver)
   #01 /system/lib/libaudioflinger.so (android::AudioFlinger::RecordThread::threadLoop()+4940)
   ```
3. `audioserver` und `vendor.audio-hal` starteten neu (`12-07 12:38:13`), und `com.msp1974.vacompanion` öffnete sofort wieder dauerhaft das Mikrofon mit `AudioSource.VOICE_RECOGNITION` (`riid:175`, `amzn_mt_spi_pcm` dauerhaft `RUNNING`).
4. **Bestätigte Upstream-Issues mit exakt demselben Fehlerbild:**
   - [`amazon-oss/releases#25`](https://github.com/amazon-oss/releases/issues/25): Auf Echo-Show-LineageOS-18.1-Builds mit `amazon_wrapper` führt paralleler Mikrofon-Capture (`VOICE_RECOGNITION` / `MIC`) zum Absturz des Audio-HAL bzw. dazu, dass **der Lautsprecher komplett stumm bleibt, solange VACA das Mikrofon offen hält** — obwohl Android `playing`, unmuted und maximale Lautstärke meldet. Sobald VACA das Mikrofon freigibt (Mute-Switch AN) oder das Gerät neu gestartet wird, funktioniert die Wiedergabe wieder.
   - [`msp1974/ViewAssist_Companion_App#221`](https://github.com/msp1974/ViewAssist_Companion_App/issues/221): Bekanntes Echo-Show-5-LineageOS-Problem („Audio output stops working after 24h/overnight; volume buttons have no effect; only reboot recovers“).

> **Wichtiger Diagnose-Hinweis für zukünftige Agents:**
> Auf `LineageOS 18.1-20260624-UNOFFICIAL-checkers` löst **`dumpsys media.audio_flinger`** zuverlässig einen `SIGSEGV` (NULL-Pointer-Dereferenzierung in `android::hardware::audio::V2_0::implementation::Device::debug()`) im `vendor.audio-hal` aus und startet `audioserver` neu! **Auf diesem Gerät für Audio-Diagnose daher nur `dumpsys audio` und `dumpsys media.audio_policy` verwenden, nicht `dumpsys media.audio_flinger`.**

---

## 3. Verifizierte Fakten & Ausschlüsse

| Prüfpunkt | Ergebnis | Beleg |
|---|---|---|
| Zeitzone (UTC-Verdacht) | **Widerlegt** | HA `Europe/Berlin` (+01:00), Echo Show 5 `Europe/Amsterdam` (+01:00), `date` = `Tue Dec 8 10:12:04 CET 2026`. `+00:00` in HA-Timestamp-Sensoren ist nur HA-interne UTC-Normalisierung. |
| MQTT / WLAN / Heartbeat | **100 % stabil** | `online = on` durchgehend seit 05.12. 21:31; 811 Heartbeats (20:00–09:30), 0 Lücken > 130 s. |
| HA-Automation / Fehlbedienung | **Ausgeschlossen** | Keine Automation änderte Wecker-Entitäten. Nur manuelle Änderungen um 07:51 (`ziellautstarke -> 56`, `weckzeit -> 08:00`). |
| `AlarmManager` / Doze | **100 % pünktlich** | `device_idle_wake_from_idle` um `07:00:00.000`, `07:29:59.999`, `08:00:00.001`. |
| `fallback_alarm.wav` | **Valide & laut** | 22050 Hz, 16-bit mono PCM, `peak = 24176/32767`, `rms = 8589.5`. |
| Mute / DND / BT / Klinke | **Alles inaktiv** | `STREAM_ALARM Muted: false`, `Master mute: off`, `ZEN_MODE_OFF`, Bluetooth `STATE_DISCONNECTED`, 3,5-mm `h2w = 0`, VACA `stumm = off` / `nicht_storen = off`, `AUDIO_ALARM_VOLUME = allow`. |
| Verwaistes Zweitgerät in HA | **Gefunden** | Neben aktivem `SZ_Nachttisch-Wecker` (`05dbf21b…`) existiert noch altes MQTT-Gerät `HA Extended Alarm Clock` (`16002ecc…`, letzter Heartbeat 05.12. 11:32 UTC). Kann in HA aufgeräumt werden. |

---

## 4. Sekundengenauer Zeitstrahl (07.12. 20:00 – 08.12. 08:02 CET)

- **07.12. 12:38:12.936:** `audioserver` Crash (`SIGABRT`, `RecordThread::threadLoop`), Neustart + VACA Mic-Capture (`riid:175`, `VOICE_RECOGNITION`) wieder aktiv.
- **08.12. 00:00:00.047:** `BroadcastQueue: Background execution not allowed` für manifest-registriertes `ACTION_DATE_CHANGED`.
- **08.12. 07:00:00.000:** 07:00-Wecker ausgelöst → `AlarmRingingActivity` Vollbild (`07:00:00.704`–`07:15:00.375`), `AudioTrack piid:15` gestartet (`07:00:01.104`), `STREAM_ALARM` `6 -> 3/7` (wegen `target_volume = 47 %`, das um `07:00:00.581` erstmals verspätet in HA erschien). Kein Watchdog-Fallback über 10 min → ExoPlayer-Position lief normal weiter.
- **08.12. 07:10:00.356:** Eskalation → `AudioTrack` gestoppt, `LocalTonePlayer` (`MediaPlayer piid:23`, `fallback_alarm.wav`) gestartet (`07:10:00.462`), `STREAM_ALARM` auf **`7/7` (100 %)**.
- **08.12. 07:15:00.355:** Auto-Ende (`auto_end`, `source=tone`, `escalated=true`), Nachwecker für `07:30:00` geplant.
- **08.12. 07:29:59.999:** Nachwecker ausgelöst → `AlarmRingingActivity` Vollbild, `LocalTonePlayer` (`MediaPlayer piid:31`) gestartet bei `90 %` (`6/7`), um `07:40:00.147` Eskalation auf **`7/7` (100 %)**, um `07:45:00.146` Auto-Ende.
- **08.12. 07:51:18 / 07:51:25:** Nutzer stellt via HA `ziellautstarke = 56` und `weckzeit = 08:00`.
- **08.12. 08:00:00.001:** Testwecker ausgelöst → `AlarmRingingActivity` Vollbild, `AudioTrack piid:39` gestartet (`08:00:00.792`), `stream_ok` (`position_ms: 131`) um `08:00:01.167`. `STREAM_ALARM` startet bei `3/7` (`Min w/o perm: 3`) und steigt bis `08:01:24.339` auf `4/7`.
- **08.12. 08:01:24–25:** Nutzer drückt 2× Hardware-Lauter-Taste (`adjustSuggestedStreamVolume dir:ADJUST_RAISE`) — weiterhin stumm; `fadeRunnable` schreibt `STREAM_ALARM` ab `08:01:26` alle 2 s zurück auf `4/7`.
- **08.12. 08:01:35.037:** Nutzer tippt STOPP am Display → `last_alarm = stopped` (`source=radio`), `STREAM_ALARM` zurück auf `6/7`.

---

## 5. Gefundene & gefixte App-Bugs (siehe auch `CHANGELOG.md`)

1. **Paho `maxInflight = 10` (Default) verwarf QoS-1-Nachrichten (`MqttForegroundService.kt`):**
   - `publishAllStates()` sendete 16 QoS-1-Nachrichten auf einmal; bei Alarmstart/-stopp wurden >30 QoS-1-Publishes gleichzeitig eingestellt. Events wie `stream_ok` (07:00), `escalated` (07:10), `auto_end` (07:45) und `stopped` (08:01:35) sowie `target_volume` (#13) gingen dadurch verloren.
   - **Fix:** `maxInflight = 128` + Diff-Cache (`lastPublishedStates`), Voll-Publish nur bei Connect/HA-Birth.
2. **Fade-Loop überschrieb alle 2 s Hardware-Lautstärke & ignorierte `Min w/o perm: 3` (`VolumeController.kt`, `AlarmRingingService.kt`):**
   - **Fix:** Nur schreiben bei echtem Index-Wechsel, Post-Clamp-Index merken, manuelle Hardware-Tasten-Änderung erkennen und Fade abbrechen, weiches Software-Fade via `exoPlayer.volume` unterhalb der Hardware-Grenze.
3. **Fehlender `AudioFocus` & fehlende Audio-Diagnose (`AlarmRingingService.kt`, `VolumeController.kt`):**
   - **Fix:** `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` (`USAGE_ALARM`) anfordern/freigeben + Audio-Diagnose-Log beim Weckstart (inkl. Warnung bei aktiven Mikrofon-Aufnahmen).
4. **Blockierter `ACTION_DATE_CHANGED`-Broadcast (`AndroidManifest.xml`, `MqttForegroundService.kt`):**
   - **Fix:** Dynamische Registrierung im `MqttForegroundService` statt Manifest.
5. **`exceptions_count` fehlte in MQTT-Discovery (`HaDiscoveryBuilder.kt`):**
   - **Fix:** Diagnose-Sensor `exceptions_count` ergänzt (jetzt 24 Discovery-Entitäten).
6. **Dreifaches `finishAndRemoveTask()` (`AlarmRingingActivity.kt`):**
   - **Fix:** `closeSafely()` mit `if (!isFinishing && !isDestroyed)`.

---

## 6. Empfehlungen für Echo Show 5 (OS / VACA / Home Assistant)

### OS-Optionen für Echo Show 5 1st Gen (`checkers`, MT8163)
- **Kein Android 12+ verfügbar:** Aufgrund des alten MediaTek-MT8163-Kernels (4.9) bleibt **LineageOS 18.1 (Android 11)** die einzige OS-Basis.
- **Aktuell installiert:** `LineageOS 18.1-20260624-UNOFFICIAL-checkers` (Juni 2026 — veraltet).
- **Option 1 – Neueres `amazon-oss` LineageOS 18.1 (`checkers`):** Neuere Builds auf [`github.com/amazon-oss/releases`](https://github.com/amazon-oss/releases) (ab Herbst 2026, inkl. Audio-Fixes aus Issue #25; Hinweis: Teile des Mic-Capture-vs.-Playback-Problems mit VACA wurden dort auch in neueren Builds teils noch beobachtet).
- **Option 2 – `lineageos-echo-kiosk-satellite` (empfohlen bei Wechsel weg von VACA):** [`github.com/jxlarrea/lineageos-echo-kiosk-satellite`](https://github.com/jxlarrea/lineageos-echo-kiosk-satellite) (aktueller `checkers`-Stand Nov/Dez 2026: `2026.11.5-checkers`, inkl. OTA-Updates via `EchoService`). Baut auf `amazon-oss` LineageOS 18.1 auf, **umgeht aber für das Mikrofon das problematische Amazon-Audio-HAL-Processing** (Raw-Mic + eigener Echo-Canceller → Wake-Word über laufende Musik/Wecker ohne Stummschaltung) und ersetzt VACA durch *Kiosk Satellite*.

### Sofort-Mitigations (ohne Neu-Flashen, direkt in Home Assistant umsetzbar)
1. **VACA-Mikrofon beim Wecken / nachts stummschalten:**
   - HA-Automation: Wenn `binary_sensor.sz_nachttisch_wecker_klingelt` auf `on` geht (oder generell im Schlafmodus nachts), `switch.nachttisch_stumm` auf `on` schalten (VACA gibt das Mic frei → Echo-Show-Audio-HAL spielt wieder normal); nach Wecker-Ende wieder `off`.
2. **Täglicher präventiver Neustart (z. B. 03:30 Uhr):**
   - Per `androidtv.adb_command` (`command: "reboot"`) auf `media_player.android_tv_192_168_42_54`. Da unsere App Direct-Boot-fähig ist (`LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED`), startet sie automatisch neu und plant alle Wecker wieder ein.
3. **HA-Fallback-Eskalation (Sicherheitsnetz):**
   - Wenn `event.sz_nachttisch_wecker_weckereignisse` mit `event_type: escalated` oder `auto_end` feuert, zusätzlich ein zweites Gerät alarmieren (z. B. Sonos / Smartphone-Push / Schlafzimmerlicht).
