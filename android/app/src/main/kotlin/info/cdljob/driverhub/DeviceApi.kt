package info.cdljob.driverhub

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object DeviceApi {
    private const val BASE_URL = "https://cdljob.info"
    private const val PREFS = "cdl_device_api"
    private const val PUSH_REGISTERED = "push_registered"
    private const val PUSH_REGISTERED_AT = "push_registered_at"
    private const val PUSH_TOKEN = "push_token"
    // Disabled until backend token ownership migration and device QA are complete.
    private const val AUTH_V2_ENABLED = false
    private var enrolledIdentity: String? = null
    private val executor = Executors.newSingleThreadExecutor()

    private fun deviceId(context: Context): String {
        return Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?: "android-unknown"
    }

    private fun appVersion(context: Context): String {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    fun isPushRegistered(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = prefs.getLong(PUSH_REGISTERED_AT, 0L)
        return prefs.getBoolean(PUSH_REGISTERED, false) && at > 0 &&
            System.currentTimeMillis() - at < 24L * 60L * 60L * 1000L
    }

    fun registerPushToken(context: Context, token: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(PUSH_TOKEN, token).apply()
        setNotificationsEnabled(context, isRoadMonitoringEnabled(context))
    }

    private fun isRoadMonitoringEnabled(context: Context): Boolean =
        context.getSharedPreferences("cdl_settings", Context.MODE_PRIVATE)
            .getBoolean("cdl_road_monitoring_enabled", false)

    fun setNotificationsEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = prefs.getString(PUSH_TOKEN, null) ?: return
        val body = JSONObject()
            .put("device_id", deviceId(context))
            .put("platform", "android")
            .put("push_token", token)
            .put("app_version", appVersion(context))
            .put("enabled", enabled)

        post(context, "/api/mobile-device-register", body) { ok, response ->
            val accepted = ok && response?.optBoolean("registered", false) == true
            prefs.edit()
                .putBoolean(PUSH_REGISTERED, accepted)
                .putLong(PUSH_REGISTERED_AT, if (accepted) System.currentTimeMillis() else 0L)
                .apply()
            if (!accepted) android.util.Log.w("CDLPush", "Device token registration failed")
            else if (enabled && response?.optJSONObject("push")?.optBoolean("configured", false) != true)
                android.util.Log.w("CDLPush", "Device registered, but backend push provider is unavailable")
        }
    }

    fun updateLocation(
        context: Context,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Float?,
        heading: Float?,
        onPushStatus: ((Boolean?) -> Unit)? = null
    ) {
        val body = JSONObject()
            .put("device_id", deviceId(context))
            .put("platform", "android")
            .put("latitude", latitude)
            .put("longitude", longitude)
            .put("accuracy_meters", accuracyMeters)
            .put("heading", heading)
            .put("app_version", appVersion(context))
            .put("enabled", isRoadMonitoringEnabled(context))

        post(context, "/api/mobile-device-location", body) { ok, response ->
            // null is network failure; do not claim the provider is disabled.
            val configured = if (ok && response?.optJSONObject("push") != null)
                response.optJSONObject("push").optBoolean("configured", false)
            else null
            onPushStatus?.invoke(configured)
        }
    }

    private fun post(
        context: Context,
        path: String,
        body: JSONObject,
        callback: ((Boolean, JSONObject?) -> Unit)? = null
    ) {
        executor.execute {
            try {
                val identity = if (AUTH_V2_ENABLED) DeviceCredentials.loadOrCreate(context) else null
                if (identity != null) {
                    if (enrolledIdentity != identity.installationId) {
                        val enrollment = JSONObject().put("installation_id", identity.installationId).put("platform", "android")
                        val (ok, response) = request("/api/mobile-device-enroll", enrollment, identity.credential)
                        if (!ok || response?.optBoolean("enrolled", false) != true) {
                            callback?.invoke(false, null)
                            return@execute
                        }
                        enrolledIdentity = identity.installationId
                    }
                    body.put("device_id", identity.installationId)
                }
                val (ok, response) = request(path, body, identity?.credential)
                if (!ok && identity != null && path == "/api/mobile-device-register" &&
                    response?.optString("error") == "Push token registration conflict") {
                    val migration = JSONObject().put("action", "start")
                        .put("installation_id", identity.installationId).put("platform", "android")
                        .put("legacy_device_id", deviceId(context))
                        .put("push_token", body.optString("push_token"))
                    request("/api/mobile-device-migrate", migration, identity.credential)
                }
                if (!ok && identity != null) enrolledIdentity = null
                callback?.invoke(ok, response)
            } catch (_: Exception) {
                callback?.invoke(false, null)
            }
        }
    }

    // Challenge is received via the provider, not returned by the migration API.
    fun confirmMigration(context: Context, installationId: String?, proof: String?) {
        if (!AUTH_V2_ENABLED || installationId == null || proof == null ||
            !proof.matches(Regex("[a-f0-9]{64}"))) return
        executor.execute {
            try {
                val identity = DeviceCredentials.loadOrCreate(context)
                if (identity.installationId != installationId) return@execute
                val body = JSONObject().put("action", "confirm")
                    .put("installation_id", installationId).put("platform", "android").put("proof", proof)
                val (ok, response) = request("/api/mobile-device-migrate", body, identity.credential)
                if (ok && response?.optBoolean("migrated", false) == true) {
                    enrolledIdentity = identity.installationId
                    setNotificationsEnabled(context, isRoadMonitoringEnabled(context))
                }
            } catch (_: Exception) {
                android.util.Log.w("CDLPush", "Secure token migration unavailable")
            }
        }
    }

    private fun request(path: String, body: JSONObject, credential: String?): Pair<Boolean, JSONObject?> {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "POST"
                    if (credential != null) setRequestProperty("Authorization", "Bearer " + credential)
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "CDLHubAndroid/" + BuildConfig.VERSION_NAME)
                }

                connection.outputStream.use {
                    it.write(body.toString().toByteArray(Charsets.UTF_8))
                }

                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val json = try {
                    if (text.isBlank()) null else JSONObject(text)
                } catch (_: Exception) {
                    null
                }

                return Pair(code in 200..299, json)
            } catch (_: Exception) {
                return Pair(false, null)
            } finally {
                connection?.disconnect()
            }
    }
}
