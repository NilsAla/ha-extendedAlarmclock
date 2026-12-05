package de.alaze.haextendedalarmclock.web

import de.alaze.haextendedalarmclock.ota.OtaReleaseInfo
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets

class LocalWebServerTest {

    private lateinit var server: LocalWebServer
    private lateinit var fakeDelegate: FakeDelegate

    private class FakeDelegate : WebServerDelegate {
        var hash: String = ""
        var salt: String = ""
        var mqttHost: String = ""
        var mqttPass: String = "super_secret_broker_pw"
        var lastAction: String? = null

        override fun getAppVersion(): String = "1.1.0"
        override fun hasWebPassword(): Boolean = hash.isNotBlank() && salt.isNotBlank()
        override fun getWebPasswordHashAndSalt(): Pair<String, String> = hash to salt
        override fun saveWebPasswordHashAndSalt(hash: String, salt: String) {
            this.hash = hash
            this.salt = salt
        }

        override fun buildStatusJson(webRunning: Boolean, webPort: Int, webUrl: String?): JSONObject =
            JSONObject().apply {
                put("ok", true)
                put("app_version", "1.1.0")
                put("mqtt", JSONObject().apply {
                    put("host", mqttHost)
                    put("has_password", mqttPass.isNotBlank())
                })
                put("web", JSONObject().apply {
                    put("running", webRunning)
                    put("port", webPort)
                    put("has_password", hasWebPassword())
                })
            }

        override fun setWeekly(time: String?, days: Set<Int>?, enabled: Boolean?): Result<Unit> = Result.success(Unit)
        override fun setOnce(dateTimeRaw: String): Result<Unit> = Result.success(Unit)
        override fun setExceptionsJson(datesJson: String): Result<Unit> = Result.success(Unit)
        override fun setOptions(
            streamUrl: String?,
            fadeStartPercent: Int?,
            targetVolumePercent: Int?,
            fadeDurationSec: Int?,
            escalationMinutes: Int?,
            autoEndMinutes: Int?,
            nachweckerOffsetMinutes: Int?,
            snoozeMinutes: Int?,
            clearCustomTone: Boolean
        ): Result<Unit> = Result.success(Unit)

        override fun setMqttConfig(
            host: String?,
            port: Int?,
            username: String?,
            password: String?,
            clientId: String?,
            topicPrefix: String?,
            deviceName: String?,
            useTls: Boolean?,
            clearPassword: Boolean
        ): Result<Unit> {
            if (host != null) mqttHost = host
            if (clearPassword) mqttPass = "" else if (password != null) mqttPass = password
            return Result.success(Unit)
        }

        override fun setOtaConfig(
            githubRepo: String?,
            githubToken: String?,
            directApkUrl: String?,
            clearToken: Boolean
        ): Result<Unit> = Result.success(Unit)

        override fun checkOtaUpdate(): Result<OtaReleaseInfo> = Result.success(
            OtaReleaseInfo("1.2.0", "https://example.com/app.apk", "app.apk", true, false, false)
        )

        override fun triggerOtaInstall(force: Boolean): Result<Unit> = Result.success(Unit)

        override fun executeAction(action: String): Result<JSONObject> {
            lastAction = action
            return Result.success(JSONObject().put("ok", true))
        }

        override fun loadIndexHtml(): ByteArray =
            "<!doctype html><html><body>OK</body></html>".toByteArray(StandardCharsets.UTF_8)
    }

    @Before
    fun setUp() {
        fakeDelegate = FakeDelegate()
        server = LocalWebServer(
            delegate = fakeDelegate,
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress()
        )
        assertTrue(server.start())
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun http(method: String, path: String, body: String? = null, token: String? = null): Pair<Int, String> {
        val conn = (URL("http://127.0.0.1:${server.boundPort}$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5000
            readTimeout = 5000
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to text
    }

    @Test
    fun enforcesFirstRunSetupAuthAndProtectsConfigRoutes() {
        // 1. Unauthenticated access to /api/status must fail with 401
        val (unauthCode, _) = http("GET", "/api/status")
        assertEquals(401, unauthCode)

        // 2. Public auth state reports setup_required=true
        val (stateCode, stateBody) = http("GET", "/api/auth/state")
        assertEquals(200, stateCode)
        assertTrue(JSONObject(stateBody).getBoolean("setup_required"))

        // 3. First-run setup claims password and returns Bearer token
        val (setupCode, setupBody) = http("POST", "/api/auth/setup", """{"password":"alarm2026"}""")
        assertEquals(200, setupCode)
        val token = JSONObject(setupBody).getString("token")
        assertTrue(token.length == 64)

        // 4. Second setup attempt is locked out (409)
        val (secondSetupCode, _) = http("POST", "/api/auth/setup", """{"password":"hacked"}""")
        assertEquals(409, secondSetupCode)

        // 5. Authenticated MQTT update works and never leaks password in response
        val (mqttCode, mqttBody) = http(
            "POST",
            "/api/mqtt",
            """{"host":"192.168.42.10","port":1883}""",
            token = token
        )
        assertEquals(200, mqttCode)
        assertEquals("192.168.42.10", fakeDelegate.mqttHost)
        assertEquals("super_secret_broker_pw", fakeDelegate.mqttPass)
        assertFalse(mqttBody.contains("super_secret_broker_pw"))

        // 6. Authenticated action works
        val (actCode, _) = http("POST", "/api/action", """{"action":"test"}""", token = token)
        assertEquals(200, actCode)
        assertEquals("test", fakeDelegate.lastAction)

        // 7. Logout revokes session
        val (logoutCode, _) = http("POST", "/api/auth/logout", "{}", token = token)
        assertEquals(200, logoutCode)
        val (afterLogoutCode, _) = http("GET", "/api/status", token = token)
        assertEquals(401, afterLogoutCode)
    }
}
