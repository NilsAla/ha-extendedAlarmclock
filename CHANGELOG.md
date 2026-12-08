# Changelog

Alle relevanten Änderungen an **HA Extended Alarm Clock** werden hier mit technischer Begründung dokumentiert, damit alle beteiligten Entwickler und Agents den Kontext direkt nachvollziehen können.

---

## [v1.1.2] – 2026-12-08

### Fixed

1. **Redundante `setStreamVolume()`-IPC-Aufrufe bei OS-Clamping eliminiert (`VolumeController`, `08f3f93`)**
   - **Problem:** Solange der gewünschte Lautstärke-Index unterhalb der OS-Untergrenze lag (z. B. `targetIndex = 1` oder `2`, während Echo Show 5 auf `3/7` clampt), war `targetIndex != currentIndex` bei jedem 2-s-Tick weiterhin `true`, sodass `setStreamVolume()` unnötig erneut aufgerufen wurde.
   - **Änderung:** `lastRequestedIndex` und `VolumeController.shouldApplyStreamVolume()` eingeführt, sodass wiederholte Ticks mit unverändertem `targetIndex` keinen redundanten `AudioManager`-IPC mehr auslösen (inkl. Unit-Tests in `VolumeControllerTest`).

2. **Kein Lautstärkesprung am Fade-Ende unterhalb der Hardware-Untergrenze (`AlarmRingingService`, `08f3f93`)**
   - **Problem:** Am Ende des Fade-Ins (`progress >= 1.0`) setzte `AlarmRingingService` `exoPlayer.volume` hart auf `1f`. Bei einer konfigurierten Ziellautstärke unterhalb des Echo-Show-5-Minimums (`3/7 ≈ 43 %`, z. B. 30 %) führte das am Fade-Ende zu einem hörbaren Sprung nach oben.
   - **Änderung:** `exoPlayer.volume` bleibt am Fade-Ende auf dem berechneten `softwareGain`, sodass auch Ziellautstärken unterhalb von 43 % exakt gehalten werden.

---

## [v1.1.1] – 2026-12-08

> Kontext & vollständiger Diagnosebericht zum Vorfall vom 08.12.2026 (stummer Wecker auf Echo Show 5):
> siehe [`docs/INCIDENT_2026-12-08_SILENT_ALARM.md`](docs/INCIDENT_2026-12-08_SILENT_ALARM.md).

### Fixed

1. **MQTT-Nachrichtenverlust bei Bursts behoben (`MqttForegroundService`)**
   - **Problem:** `MqttConnectOptions` ließ Eclipse Pahos Standardwert `maxInflight = 10` unverändert. `publishAllStates()` feuerte jedoch bei jedem Zustandswechsel **16 QoS-1-Nachrichten** in enger Schleife ab (bei Alarmstart/-stopp 2–3× direkt hintereinander → 32–48 gleichzeitige QoS-1-Publishes). Dadurch warf Paho `MqttException (32202): Too many publishes in progress` und verwarf sowohl spätere State-Topics (z. B. `target_volume` an Position 13, das tagelang auf `70` statt `47` in HA hängen blieb) als auch unmittelbar folgende `alarm_event`-Meldungen (`stream_ok`, `escalated`, `auto_end`, `stopped`).
   - **Änderung:**
     - `options.maxInflight = 128` in `MqttForegroundService.connectOrReconnect()` gesetzt.
     - Diff-Cache (`lastPublishedStates`) eingeführt: Bei laufenden Updates werden nur noch tatsächlich geänderte Topics publiziert; bei Reconnect und Home-Assistant-Birth-Message (`homeassistant/status = online`) wird der Cache geleert und der Vollstatus forciert (`forceAll = true`).

2. **Lautstärke-Fade-Loop & Hardware-Tasten-Konflikt behoben (`VolumeController`, `AlarmRingingService`)**
   - **Problem:** `fadeRunnable` rief 100 s lang alle 2 s `AudioManager.setStreamVolume(STREAM_ALARM, index, 0)` auf — selbst bei unverändertem Index. Auf dem Echo Show 5 (LineageOS 18.1 `checkers`) hat `STREAM_ALARM` nur 7 Stufen und ein nicht-privilegiertes Minimum von `3/7` (~43 %). Dadurch:
     - wurden 15–49 % vom OS still auf Index `3` geclampt (kein weiches Fade-In),
     - überschrieb `fadeRunnable` manuelle Lauter-Tastendrücke am Gerät (z. B. 08:01:24) 1–2 s später wieder nach unten.
   - **Änderung:**
     - `VolumeController.setAlarmVolumePercent()` schreibt nur noch bei tatsächlicher Index-Änderung (oder `force = true`) und merkt sich den *effektiven* Post-Clamp-Index (`lastEffectiveIndex`).
     - `VolumeController.hasUserAdjustedVolume()` erkennt echte manuelle Hardware-Tasten-Änderungen ohne Fehlalarme durch OS-Clamping; `AlarmRingingService` beendet daraufhin das Fade-In und setzt `exoPlayer.volume = 1f`.
     - Ergänzender Software-Fade (`VolumeController.computeSoftwareGain()`, `0.15f..1.0f`) auf `ExoPlayer.volume`, damit das Fade-In auch unterhalb der Hardware-Untergrenze (`3/7`) sauber und weich startet.
     - Neue Unit-Tests in `VolumeControllerTest.kt`.

3. **Fehlender `AudioFocus` & fehlende Audio-Diagnose beim Weckstart (`AlarmRingingService`, `VolumeController`)**
   - **Problem:** Weder `ExoPlayer` (`handleAudioFocus = false`) noch `LocalTonePlayer` forderten AudioFocus an, sodass konkurrierende Apps (insbesondere ViewAssist Companion / VACA) nicht sauber über den aktiven Alarm informiert wurden. Zudem fehlten bei stummem OS-HAL jegliche Audio-Subsystem-Diagnosedaten im App-Log.
   - **Änderung:**
     - `AlarmRingingService` fordert beim Weckstart `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` für `USAGE_ALARM` an und gibt ihn beim Beenden/Zerstören wieder frei (ein fehlgeschlagener Focus-Request bricht den Wecker niemals ab).
     - `VolumeController.logAudioDiagnostics()` loggt beim Alarmstart `STREAM_ALARM`-Index/Max, `isStreamMute`, `ringerMode`, `audioMode`, aktive Output-Devices sowie die Anzahl aktiver Mikrofon-Aufnahmen (`activeRecordingConfigurations`, inkl. Warnhinweis auf den Echo-Show-5-HAL-Konflikt).

4. **Blockierter Mitternachts-Broadcast `ACTION_DATE_CHANGED` behoben (`AndroidManifest.xml`, `MqttForegroundService`)**
   - **Problem:** Android 11 blockierte die Manifest-Zustellung des impliziten Broadcasts `android.intent.action.DATE_CHANGED` jede Nacht um `00:00:00` (`BroadcastQueue: Background execution not allowed`).
   - **Änderung:** `ACTION_DATE_CHANGED` aus dem Manifest entfernt und dynamisch im dauerhaft laufenden `MqttForegroundService` registriert (inkl. sauberem `unregisterReceiver` in `onDestroy()`).

5. **Fehlende HA-Discovery-Entität für `exceptions_count` ergänzt (`HaDiscoveryBuilder`)**
   - **Problem:** `MqttForegroundService` publizierte bereits `$prefix/state/exceptions_count`, aber `HaDiscoveryBuilder` deklarierte keinen zugehörigen Sensor (daher fehlte „Ausnahmen-Anzahl“ in Home Assistant).
   - **Änderung:** Diagnose-Sensor `exceptions_count` („Ausnahmen-Anzahl“) in `HaDiscoveryBuilder.kt` hinzugefügt und `HaDiscoveryBuilderTest.kt` auf 24 Entitäten erweitert.

6. **Dreifache `finishAndRemoveTask()`-Aufrufe in `AlarmRingingActivity` vermieden**
   - **Problem:** Beim Stopp/Auto-Ende riefen Button-Handler, `onStateChanged` und `ACTION_CLOSE_RINGING_UI`-Broadcast gleichzeitig `finishAndRemoveTask()` auf (`ActivityTaskManager: Duplicate finish request`).
   - **Änderung:** Durch `closeSafely()` (`if (!isFinishing && !isDestroyed) finishAndRemoveTask()`) abgesichert.

---

## [v1.1.0] / [1.0.6] – 2026-12-05 (Bestandsstand vor diesem Incident)

- GitHub-Release `v1.1.0` (`dde1352`): Web-UI-Server inkl. Remote-Passwort-Reset, OTA-Update-Manager (`cf26958`), verbesserte Ringing-Sichtbarkeit über Lockscreen/VACA (`752fe57`), MQTT-Discovery für 23 Entitäten (auf dem Echo Show 5 lief bis zum Vorfall CI-Build `1.0.6`).
