package top.niunaijun.blackboxa.data

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import top.niunaijun.blackboxa.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

internal object DeviceActivation {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var verifiedDevice: String? = null

    fun isActive(context: Context) = verifiedDevice?.let { it == deviceId(context) } == true

    fun withAccess(activity: AppCompatActivity, unlocked: () -> Unit) {
        val key = prefs(activity).getString("key", null)
        when {
            isActive(activity) -> unlocked()
            key != null -> verify(activity, key, unlocked)
            else -> options(activity, unlocked)
        }
    }

    private fun options(activity: AppCompatActivity, unlocked: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Activate CALL ME")
            .setMessage("A one-time USD 30 crypto purchase activates uploads and app cloning on this device.")
            .setPositiveButton("Crypto checkout") { _, _ ->
                request(activity, "create") { invoice(activity, it.getJSONObject("invoice"), unlocked) }
            }
            .setNeutralButton("Check payment") { _, _ -> checkPayment(activity, unlocked) }
            .setNegativeButton("Enter key") { _, _ ->
                val input = EditText(activity).apply { hint = "Activation key"; setSingleLine() }
                MaterialAlertDialogBuilder(activity).setTitle("Enter activation key").setView(input)
                    .setPositiveButton("Activate") { _, _ -> verify(activity, input.text.toString().trim(), unlocked) }
                    .setNegativeButton("Cancel", null).show()
            }.show()
    }

    private fun verify(activity: AppCompatActivity, key: String, unlocked: () -> Unit) {
        request(activity, "verify", key) {
            if (it.optBoolean("active")) {
                activate(activity, key)
                unlocked()
            } else {
                prefs(activity).edit().remove("key").apply()
                Toast.makeText(activity, "This key is invalid for this device.", Toast.LENGTH_LONG).show()
                options(activity, unlocked)
            }
        }
    }

    private fun invoice(activity: AppCompatActivity, invoice: JSONObject, unlocked: () -> Unit) {
        val address = invoice.getString("address")
        val amount = invoice.getString("amount")
        val currency = invoice.getString("currency").uppercase()
        MaterialAlertDialogBuilder(activity)
            .setTitle("Crypto activation checkout")
            .setMessage("Send exactly $amount $currency to:\n\n$address")
            .setPositiveButton("Check payment") { _, _ -> checkPayment(activity, unlocked) }
            .setNeutralButton("Copy address") { _, _ ->
                copy(activity, "Payment address", address)
                invoice(activity, invoice, unlocked)
            }.setNegativeButton("Close", null).show()
    }

    private fun checkPayment(activity: AppCompatActivity, unlocked: () -> Unit) {
        request(activity, "status") { result ->
            val key = result.optString("key")
            val status = result.optString("status")
            if (status == "finished" && key.isNotBlank()) {
                activate(activity, key)
                MaterialAlertDialogBuilder(activity).setTitle("Device activated")
                    .setMessage("Save this key to restore activation on this device.\n\n$key")
                    .setNeutralButton("Copy key") { _, _ -> copy(activity, "Activation key", key); unlocked() }
                    .setPositiveButton("Continue") { _, _ -> unlocked() }.show()
            } else {
                Toast.makeText(activity, "Payment status: ${status.replace('_', ' ')}", Toast.LENGTH_LONG).show()
                val pending = result.optJSONObject("invoice")
                if (pending == null) options(activity, unlocked) else invoice(activity, pending, unlocked)
            }
        }
    }

    private fun activate(context: Context, key: String) {
        prefs(context).edit().putString("key", key).apply()
        verifiedDevice = deviceId(context)
    }

    private fun request(
        activity: AppCompatActivity, action: String, key: String? = null, onSuccess: (JSONObject) -> Unit
    ) {
        val context = activity.applicationContext
        executor.execute {
            val result = runCatching {
                val body = JSONObject().put("action", action).put("device", deviceId(context))
                if (action == "verify") body.put("key", key) else body.put("claim", checkoutClaim(context))
                val url = URL("${BuildConfig.BACKEND_BASE_URL}/device-activation")
                check(url.protocol == "https")
                val connection = url.openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "POST"
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.connectTimeout = 10000
                    connection.readTimeout = 20000
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val ok = connection.responseCode in 200..299
                    val response = (if (ok) connection.inputStream else connection.errorStream)
                        ?.bufferedReader()?.use { it.readText() }
                    val json = response?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (!ok || json == null) error(json?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "Activation service unavailable. Try again shortly.")
                    json
                } finally {
                    connection.disconnect()
                }
            }
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    result.fold(onSuccess) {
                        Toast.makeText(activity, it.message ?: "Activation unavailable.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun deviceId(context: Context): String {
        val id = requireNotNull(Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID))
        return MessageDigest.getInstance("SHA-256").digest("callme-device:$id".toByteArray()).hex()
    }

    private fun checkoutClaim(context: Context): String {
        val prefs = prefs(context)
        return prefs.getString("claim", null) ?: ByteArray(32).also(SecureRandom()::nextBytes).hex().also {
            check(prefs.edit().putString("claim", it).commit())
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun prefs(context: Context) = context.getSharedPreferences("callme_activation", Context.MODE_PRIVATE)

    private fun copy(context: Context, label: String, value: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, value))
    }
}
