package de.alaze.haextendedalarmclock.web

import de.alaze.haextendedalarmclock.BuildConfig
import de.alaze.haextendedalarmclock.model.ValidationUtils
import de.alaze.haextendedalarmclock.ota.OtaReleaseInfo
import de.alaze.haextendedalarmclock.util.AlarmLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Abstract backend bridge so LocalWebServer can be cleanly unit-tested on JVM
 * without requiring Android framework classes.
 */
interface WebServerDelegate {
    fun getAppVersion(): String = BuildConfig.VERSION_NAME
    fun hasWebPassword(): Boolean
    fun getWebPasswordHashAndSalt(): Pair<String, String>
    fun saveWebPasswordHashAndSalt(hash: String, salt: String)
    fun buildStatusJson(webRunning: Boolean, webPort: Int, webUrl: String?): JSONObject

    fun setWeekly(time: String?, days: Set<Int>?, enabled: Boolean?): Result<Unit>
    fun setOnce(dateTimeRaw: String): Result<Unit>
    fun setExceptionsJson(datesJson: String): Result<Unit>
    fun setOptions(
        streamUrl: String?,
        fadeStartPercent: Int?,
        targetVolumePercent: Int?,
        fadeDurationSec: Int?,
        escalationMinutes: Int?,
        autoEndMinutes: Int?,
        nachweckerOffsetMinutes: Int?,
        snoozeMinutes: Int?,
        clearCustomTone: Boolean
    ): Result<Unit>

    fun setMqttConfig(
        host: String?,
        port: Int?,
        username: String?,
        password: String?,
        clientId: String?,
        topicPrefix: String?,
        deviceName: String?,
        useTls: Boolean?,
        clearPassword: Boolean
    ): Result<Unit>

    fun setOtaConfig(
        githubRepo: String?,
        githubToken: String?,
        directApkUrl: String?,
        clearToken: Boolean
    ): Result<Unit>

    fun checkOtaUpdate(): Result<OtaReleaseInfo>
    fun triggerOtaInstall(force: Boolean): Result<Unit>

    fun executeAction(action: String): Result<JSONObject>
    fun loadIndexHtml(): ByteArray
}

/**
 * Lightweight, zero-dependency HTTP/1.1 server running inside the app on the local Wi-Fi network.
 * Provides a live status dashboard and configuration interface (MQTT, alarms, audio, OTA)
 * protected by first-run password setup and PBKDF2 + Bearer session authentication.
 */
class LocalWebServer(
    private val delegate: WebServerDelegate,
    val authManager: WebAuthManager = WebAuthManager(),
    private val preferredPort: Int = DEFAULT_PORT,
    private val bindAddress: InetAddress? = null
) {

    private val running = AtomicBoolean(false)
    private val setupLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var boundPort: Int = preferredPort
        private set

    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    val isRunning: Boolean
        get() = running.get() && serverSocket?.isClosed == false

    fun getDisplayUrl(): String? {
        if (!isRunning) return null
        val ip = NetworkAddressUtil.findLocalIpv4Address() ?: return "http://<WLAN-IP>:$boundPort"
        return "http://$ip:$boundPort"
    }

    @Synchronized
    fun start(): Boolean {
        if (isRunning) return true

        val socket = bindWithFallback() ?: return false
        serverSocket = socket
        boundPort = socket.localPort
        running.set(true)

        workerPool = Executors.newFixedThreadPool(WORKER_THREADS) { r ->
            Thread(r, "HAExtAlarm-WebWorker").apply { isDaemon = true }
        }

        acceptThread = Thread({
            AlarmLog.i("Lokaler Webserver gestartet auf Port $boundPort")
            while (running.get()) {
                try {
                    val client = socket.accept()
                    workerPool?.execute { handleClient(client) }
                } catch (_: SocketException) {
                    if (running.get()) {
                        AlarmLog.w("Webserver-Socket geschlossen")
                    }
                    break
                } catch (t: Throwable) {
                    if (running.get()) {
                        AlarmLog.w("Webserver accept Fehler", t)
                    }
                }
            }
        }, "HAExtAlarm-WebAccept").apply {
            isDaemon = true
            start()
        }
        return true
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        acceptThread = null
        AlarmLog.i("Lokaler Webserver gestoppt")
    }

    private fun bindWithFallback(): ServerSocket? {
        val portsToTry = if (preferredPort == 0) {
            listOf(0)
        } else {
            (0..5).map { preferredPort + it }
        }

        for (port in portsToTry) {
            try {
                return if (bindAddress != null) {
                    ServerSocket(port, 16, bindAddress)
                } else {
                    ServerSocket(port, 16)
                }.apply {
                    reuseAddress = true
                }
            } catch (_: BindException) {
                AlarmLog.w("Webserver-Port $port bereits belegt – versuche nächsten Port")
            } catch (t: Throwable) {
                AlarmLog.e("Webserver konnte nicht an Port $port gebunden werden", t)
                return null
            }
        }
        AlarmLog.e("Kein freier Webserver-Port gefunden (ab $preferredPort)")
        return null
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"

            val request = parseHttpRequest(input) ?: return
            val response = routeRequest(request, remoteIp)
            writeHttpResponse(output, response)
        } catch (_: PayloadTooLargeException) {
            runCatching {
                writeHttpResponse(
                    socket.getOutputStream(),
                    errorResponse(413, "Anfrage zu groß (max. 64 KB)")
                )
            }
        } catch (_: IOException) {
            // Normal client disconnect or read timeout
        } catch (t: Throwable) {
            AlarmLog.w("Fehler bei Webserver-Anfrage", t)
            runCatching {
                writeHttpResponse(
                    socket.getOutputStream(),
                    jsonResponse(500, JSONObject().put("ok", false).put("error", "Interner Serverfehler"))
                )
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    private data class HttpResponse(
        val statusCode: Int,
        val statusText: String,
        val contentType: String,
        val body: ByteArray,
        val extraHeaders: Map<String, String> = emptyMap()
    )

    private fun parseHttpRequest(input: BufferedInputStream): HttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var state = 0
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            headerBuf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) return null

        val headerStr = headerBuf.toString(StandardCharsets.ISO_8859_1.name())
        val lines = headerStr.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        val reqParts = lines[0].split(" ")
        if (reqParts.size < 2) return null

        val method = reqParts[0].uppercase(Locale.ROOT)
        val rawTarget = reqParts[1]
        val path = rawTarget.substringBefore('?').trim()

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                val k = lines[i].substring(0, colon).trim().lowercase(Locale.ROOT)
                val v = lines[i].substring(colon + 1).trim()
                headers[k] = v
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (contentLength > MAX_BODY_BYTES) {
            throw PayloadTooLargeException()
        }

        val bodyBytes = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(buf, offset, contentLength - offset)
                if (read <= 0) break
                offset += read
            }
            buf.copyOf(offset)
        } else {
            ByteArray(0)
        }

        return HttpRequest(
            method = method,
            path = path,
            headers = headers,
            body = String(bodyBytes, StandardCharsets.UTF_8)
        )
    }

    private class PayloadTooLargeException : RuntimeException()

    private fun routeRequest(req: HttpRequest, remoteIp: String): HttpResponse {
        // Static UI entry point (strictly bundled index.html, no filesystem path mapping)
        if (req.method == "GET" && (req.path == "/" || req.path == "/index.html")) {
            val html = delegate.loadIndexHtml()
            return HttpResponse(
                statusCode = 200,
                statusText = "OK",
                contentType = "text/html; charset=utf-8",
                body = html,
                extraHeaders = mapOf(
                    "Cache-Control" to "no-cache",
                    "Content-Security-Policy" to "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'"
                )
            )
        }

        // Public auth state probe (never exposes secrets or private config)
        if (req.method == "GET" && req.path == "/api/auth/state") {
            val hasPassword = delegate.hasWebPassword()
            val authenticated = hasPassword && authManager.validateBearerToken(req.headers["authorization"])
            return jsonResponse(
                200,
                JSONObject().apply {
                    put("ok", true)
                    put("setup_required", !hasPassword)
                    put("authenticated", authenticated)
                    put("app_version", delegate.getAppVersion())
                }
            )
        }

        // One-time first-run password claim route (atomically locked once claimed)
        if (req.method == "POST" && req.path == "/api/auth/setup") {
            val json = parseJsonBody(req.body)
                ?: return errorResponse(400, "Ungültiger JSON-Body")
            val password = json.optString("password", "")
            if (password.length < WebAuthManager.MIN_PASSWORD_LENGTH) {
                return errorResponse(400, "Passwort muss mindestens ${WebAuthManager.MIN_PASSWORD_LENGTH} Zeichen haben")
            }
            synchronized(setupLock) {
                if (delegate.hasWebPassword()) {
                    return errorResponse(409, "Passwort wurde bereits eingerichtet")
                }
                val record = authManager.hashPassword(password)
                delegate.saveWebPasswordHashAndSalt(record.hashHex, record.saltHex)
            }
            authManager.clearLoginFailures(remoteIp)
            val token = authManager.createSession()
            return jsonResponse(
                200,
                JSONObject().apply {
                    put("ok", true)
                    put("token", token)
                }
            )
        }

        // Login route with PBKDF2 verification and per-IP rate limiting
        if (req.method == "POST" && req.path == "/api/auth/login") {
            if (!delegate.hasWebPassword()) {
                return errorResponse(400, "Bitte zuerst ein Web-Passwort festlegen")
            }
            val waitSec = authManager.checkRateLimitRemainingSec(remoteIp)
            if (waitSec > 0L) {
                return errorResponse(429, "Zu viele Fehlversuche. Bitte in $waitSec Sekunden erneut versuchen.")
            }
            val json = parseJsonBody(req.body)
                ?: return errorResponse(400, "Ungültiger JSON-Body")
            val password = json.optString("password", "")
            val (hash, salt) = delegate.getWebPasswordHashAndSalt()
            if (!authManager.verifyPassword(password, hash, salt)) {
                authManager.recordLoginFailure(remoteIp)
                return errorResponse(401, "Passwort ist falsch")
            }
            authManager.clearLoginFailures(remoteIp)
            val token = authManager.createSession()
            return jsonResponse(
                200,
                JSONObject().apply {
                    put("ok", true)
                    put("token", token)
                }
            )
        }

        // Logout route
        if (req.method == "POST" && req.path == "/api/auth/logout") {
            authManager.revokeBearerToken(req.headers["authorization"])
            return jsonResponse(200, JSONObject().put("ok", true))
        }

        // --- All routes below require an authenticated Bearer session ---
        if (!req.path.startsWith("/api/")) {
            return errorResponse(404, "Nicht gefunden")
        }

        if (!delegate.hasWebPassword()) {
            return errorResponse(401, "Ersteinrichtung erforderlich")
        }

        if (!authManager.validateBearerToken(req.headers["authorization"])) {
            return errorResponse(401, "Anmeldung erforderlich")
        }

        return when {
            req.method == "GET" && req.path == "/api/status" -> {
                jsonResponse(200, delegate.buildStatusJson(isRunning, boundPort, getDisplayUrl()))
            }

            req.method == "POST" && req.path == "/api/auth/change-password" -> {
                val json = parseJsonBody(req.body) ?: return errorResponse(400, "Ungültiger JSON-Body")
                val currentPassword = json.optString("current_password", "")
                val newPassword = json.optString("new_password", "")
                if (newPassword.length < WebAuthManager.MIN_PASSWORD_LENGTH) {
                    return errorResponse(400, "Neues Passwort muss mindestens ${WebAuthManager.MIN_PASSWORD_LENGTH} Zeichen haben")
                }
                val (hash, salt) = delegate.getWebPasswordHashAndSalt()
                if (!authManager.verifyPassword(currentPassword, hash, salt)) {
                    return errorResponse(403, "Aktuelles Passwort stimmt nicht")
                }
                val record = authManager.hashPassword(newPassword)
                delegate.saveWebPasswordHashAndSalt(record.hashHex, record.saltHex)
                authManager.invalidateAllSessions()
                val newToken = authManager.createSession()
                jsonResponse(200, JSONObject().put("ok", true).put("token", newToken))
            }

            req.method == "POST" && req.path == "/api/weekly" -> {
                val json = parseJsonBody(req.body) ?: return errorResponse(400, "Ungültiger JSON-Body")
                val time = json.optNullableString("time")
                val enabled = json.optNullableBoolean("enabled")
                val days = if (json.has("days")) {
                    val rawDays = when (val v = json.opt("days")) {
                        is JSONArray -> (0 until v.length()).map { v.optInt(it, -1) }.joinToString(",")
                        is String -> v
                        else -> ""
                    }
                    ValidationUtils.parseDays(rawDays)
                        ?: return errorResponse(400, "Ungültige Wochentage (ISO 1..7)")
                } else null

                delegate.setWeekly(time, days, enabled).fold(
                    onSuccess = { jsonResponse(200, delegate.buildStatusJson(isRunning, boundPort, getDisplayUrl())) },
                    onFailure = { errorResponse(400, it.message ?: "Speichern fehlgeschlagen") }
                )
            }

            req.method == "POST" && req.path == "/api/once" -> {
                val json = parseJsonBody(req.body) ?: return errorResponse(400, "Ungültiger JSON-Body")
                val dt = json.optString("datetime", "")
                delegate.setOnce(dt).fold(
                    onSuccess = { jsonResponse(200, delegate.buildStatusJson(isRunning, boundPort, getDisplayUrl())) },
                    onFailure = { errorResponse(400, it.message ?: "Einmalwecker ungültig") }
                )
            }

            req.method == "POST" && req.path == "/api/exceptions" -> {
                val json = parseJsonBody(req.body) ?: return errorResponse(400, "Ungültiger JSON-Body")
                val arr = json.optJSONArray("dates")
                    ?: return errorResponse(400, "Feld 'dates' (JSON-Array) fehlt")
                delegate.setExceptionsJson(arr.toString()).fold(
                    onSuccess = { jsonResponse(200, delegate.buildStatusJson(isRunning, boundPort, getDisplayUrl())) },
                    onFailure = { errorResponse(400, it.message ?: "Ausnahmedaten ungültig") }
                )
            }

            req.method == "POST" && req.path == "/api/options" -> {
                val json = parseJsonBody(req.body) ?: return errorResponse(400, "Ungültiger JSON-Body")
                delegate.setOptions(
                    streamUrl = json.optNullableString("stream_url"),
                    fadeStartPercent = json.optNullableInt("fade_start"),
                    targetVolumePercent = json.optNullableInt("target_volume"),
                    fadeDurationSec = json.optNullableInt("fade_sec"),
                    escalationMinutes = json.optNullableInt("escalation_min"),
                    autoEndMinutes = json.optNullableInt("auto_end_min"),
                    nachweckerOffsetMinutes = json.optNullableInt("nachwecker_min"),
                    snoozeMinutes = json.optNullableInt("snooze_min"),
                    clearCustomTone = json.optBoolean("clear_custom_tone", false)
                ).fold(
                    onSuccess = { jsonResponse(200, delegate.buildStatusJson(isRunning, boundPort, getDisplayUrl())) },
                    onFailure = { errorResponse(400, it.message ?: "Optionen ungültig") }
                )
            }

            req.method == "POST" && req.path == "/api/mqtt" -> {
                val json = parseJsonBody(req.body) ?: return errorResponse(400, "Ungültiger JSON-Body")
                val clearPassword = json.optBoolean("clear_password", false)
                val rawPass = if (json.has("password") && !json.isNull("password")) {
                    json.optString("password", "").takeIf { it.isNotEmpty() }
                } else null

                delegate.setMqttConfig(
                    host = json.optNullableString("host"),
                    port = json.optNullableInt("port"),
                    username = json.optNullableString("username"),
                    password = rawPass,
                    clientId = json.optNullableString("client_id"),
                    topicPrefix = json.optNullableString("prefix"),
                    deviceName = json.optNullableString("device_name"),
                    useTls = json.optNullableBoolean("tls"),
                    clearPassword = clearPassword
                ).fold(
                    onSuccess = { jsonResponse(200, delegate.buildStatusJson(isRunning, boundPort, getDisplayUrl())) },
                    onFailure = { errorResponse(400, it.message ?: "MQTT-Konfiguration ungültig") }
                )
            }

            req.method == "POST" && req.path == "/api/ota" -> {
                val json = parseJsonBody(req.body) ?: return errorResponse(400, "Ungültiger JSON-Body")
                val clearToken = json.optBoolean("clear_token", false)
                val rawToken = if (json.has("github_token") && !json.isNull("github_token")) {
                    json.optString("github_token", "").takeIf { it.isNotBlank() }
                } else null

                delegate.setOtaConfig(
                    githubRepo = json.optNullableString("github_repo"),
                    githubToken = rawToken,
                    directApkUrl = json.optNullableString("direct_url"),
                    clearToken = clearToken
                ).fold(
                    onSuccess = { jsonResponse(200, delegate.buildStatusJson(isRunning, boundPort, getDisplayUrl())) },
                    onFailure = { errorResponse(400, it.message ?: "OTA-Konfiguration ungültig") }
                )
            }

            req.method == "POST" && req.path == "/api/ota/check" -> {
                delegate.checkOtaUpdate().fold(
                    onSuccess = { rel ->
                        jsonResponse(
                            200,
                            JSONObject().apply {
                                put("ok", true)
                                put("current_version", delegate.getAppVersion())
                                put("remote_version", rel.versionName)
                                put("asset_name", rel.assetName)
                                put("is_newer", rel.isNewer)
                                put("is_direct_url", rel.isDirectUrl)
                            }
                        )
                    },
                    onFailure = { errorResponse(502, it.message ?: "Update-Prüfung fehlgeschlagen") }
                )
            }

            req.method == "POST" && req.path == "/api/ota/install" -> {
                val json = parseJsonBody(req.body) ?: JSONObject()
                val force = json.optBoolean("force", false)
                delegate.triggerOtaInstall(force).fold(
                    onSuccess = {
                        jsonResponse(
                            200,
                            JSONObject().apply {
                                put("ok", true)
                                put("started", true)
                                put("message", "Download & Installer wurden auf dem Echo Show 5 gestartet.")
                            }
                        )
                    },
                    onFailure = { errorResponse(400, it.message ?: "OTA-Start fehlgeschlagen") }
                )
            }

            req.method == "POST" && req.path == "/api/action" -> {
                val json = parseJsonBody(req.body) ?: return errorResponse(400, "Ungültiger JSON-Body")
                val action = json.optString("action", "").trim().lowercase(Locale.ROOT)
                delegate.executeAction(action).fold(
                    onSuccess = { payload ->
                        jsonResponse(200, payload.put("status", delegate.buildStatusJson(isRunning, boundPort, getDisplayUrl())))
                    },
                    onFailure = { errorResponse(400, it.message ?: "Aktion fehlgeschlagen") }
                )
            }

            else -> errorResponse(404, "Unbekannter API-Endpunkt")
        }
    }

    private fun parseJsonBody(body: String): JSONObject? {
        if (body.isBlank()) return JSONObject()
        return runCatching { JSONObject(body) }.getOrNull()
    }

    private fun JSONObject.optNullableString(key: String): String? =
        if (has(key) && !isNull(key)) optString(key) else null

    private fun JSONObject.optNullableInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        return when (val v = opt(key)) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun JSONObject.optNullableBoolean(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        return when (val v = opt(key)) {
            is Boolean -> v
            is String -> when (v.trim().lowercase(Locale.ROOT)) {
                "true", "1", "on" -> true
                "false", "0", "off" -> false
                else -> null
            }
            else -> null
        }
    }

    private fun jsonResponse(statusCode: Int, json: JSONObject): HttpResponse = HttpResponse(
        statusCode = statusCode,
        statusText = statusTextFor(statusCode),
        contentType = "application/json; charset=utf-8",
        body = json.toString().toByteArray(StandardCharsets.UTF_8),
        extraHeaders = mapOf("Cache-Control" to "no-store")
    )

    private fun errorResponse(statusCode: Int, message: String): HttpResponse =
        jsonResponse(statusCode, JSONObject().put("ok", false).put("error", message))

    private fun statusTextFor(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        409 -> "Conflict"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        502 -> "Bad Gateway"
        else -> "Internal Server Error"
    }

    private fun writeHttpResponse(output: OutputStream, response: HttpResponse) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(response.statusCode).append(' ').append(response.statusText).append("\r\n")
        sb.append("Content-Type: ").append(response.contentType).append("\r\n")
        sb.append("Content-Length: ").append(response.body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("Referrer-Policy: no-referrer\r\n")
        for ((k, v) in response.extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
        output.write(response.body)
        output.flush()
    }

    companion object {
        const val DEFAULT_PORT = 8080
        private const val WORKER_THREADS = 4
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 8 * 1024
        private const val MAX_BODY_BYTES = 64 * 1024
    }
}
