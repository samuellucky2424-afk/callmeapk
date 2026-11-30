package top.niunaijun.blackboxa.data

import android.content.Context
import org.json.JSONObject
import top.niunaijun.blackboxa.BuildConfig
import java.net.HttpURLConnection
import java.net.URL

internal object CallMeAccount {
    private fun prefs(context: Context) = context.getSharedPreferences("callme_account", Context.MODE_PRIVATE)

    fun userId(context: Context): String? = prefs(context).getString("user", null)

    fun signOut(context: Context) {
        prefs(context).edit().clear().apply()
    }

    @Synchronized
    fun signIn(context: Context, action: String, email: String, password: String): Boolean {
        val result = post("device-account", JSONObject().put("action", action).put("email", email).put("password", password))
        if (result.optBoolean("confirmationRequired")) return false
        save(context, result)
        return true
    }

    @Synchronized
    fun token(context: Context): String? {
        val stored = prefs(context)
        val token = StreamAuthManager.decrypt(stored.getString("access", null))
        if (token != null && stored.getLong("expires", 0) > System.currentTimeMillis() + 60_000) return token
        val refresh = StreamAuthManager.decrypt(stored.getString("refresh", null)) ?: return null
        return try {
            val result = post("device-account", JSONObject().put("action", "refresh").put("refreshToken", refresh))
            save(context, result)
            result.getString("accessToken")
        } catch (error: RequestError) {
            if (error.status in listOf(401, 403)) {
                signOut(context)
                null
            } else throw error
        }
    }

    private fun save(context: Context, response: JSONObject) {
        val access = StreamAuthManager.encrypt(response.getString("accessToken"))
        val refresh = StreamAuthManager.encrypt(response.getString("refreshToken"))
        check(prefs(context).edit().putString("access", access).putString("refresh", refresh)
            .putString("user", response.getString("userId"))
            .putLong("expires", System.currentTimeMillis() + response.optLong("expiresIn", 3600) * 1000).commit())
    }

    internal class RequestError(val status: Int, message: String) : Exception(message)

    fun post(path: String, body: JSONObject, token: String? = null): JSONObject {
        val url = URL("${BuildConfig.BACKEND_BASE_URL}/$path")
        check(url.protocol == "https")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "application/json")
            if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            connection.connectTimeout = 10000
            connection.readTimeout = 20000
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val ok = status in 200..299
            val response = (if (ok) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }
            val json = response?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (!ok || json == null) throw RequestError(status, json?.optString("error")?.takeIf { it.isNotBlank() }
                ?: "Service unavailable. Try again shortly.")
            return json
        } finally {
            connection.disconnect()
        }
    }
}
