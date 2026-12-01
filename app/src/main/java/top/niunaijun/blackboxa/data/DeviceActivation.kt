package top.niunaijun.blackboxa.data

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.provider.Settings
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import top.niunaijun.blackboxa.R
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

internal object DeviceActivation {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var verifiedIdentity: Pair<String, String>? = null

    fun isActive(context: Context) = verifiedIdentity?.let { it.first == CallMeAccount.userId(context) && it.second == deviceId(context) } == true

    fun withAccess(activity: AppCompatActivity, unlocked: () -> Unit) {
        val key = prefs(activity).getString("key", null)
        if (key != null) verify(activity, key, unlocked)
        else options(activity, unlocked)
    }

    fun checkOnOpen(activity: AppCompatActivity) {
        val stored = prefs(activity)
        if (CallMeAccount.userId(activity) == null) return
        val key = stored.getString("key", null)
        if (key != null) {
            if (isActive(activity)) {
                request(activity, "verify", key, silent = true) { result ->
                    if (!result.optBoolean("active")) clearActivation(activity, key)
                }
            }
            return
        }
        if (!stored.contains("claim")) return
        request(activity, "status", silent = true) { result ->
            if (!prefs(activity).contains("key")) displayApprovedKey(activity, result) {}
        }
    }

    private fun options(activity: AppCompatActivity, unlocked: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Activate CALL ME")
            .setMessage("A one-time USD 30 crypto purchase activates uploads and app cloning on this device.")
            .setPositiveButton("Pay with Bitcoin") { _, _ ->
                request(activity, "methods") { result ->
                    result.optJSONObject("method")?.let { paymentDetails(activity, it, unlocked) }
                }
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
                clearActivation(activity, key)
                if (it.optBoolean("revoked")) {
                    Toast.makeText(activity, "This device was deactivated. Contact CALL ME support.", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "This key is invalid for this device.", Toast.LENGTH_LONG).show()
                    options(activity, unlocked)
                }
            }
        }
    }

    private fun clearActivation(context: Context, key: String) {
        val stored = prefs(context)
        if (stored.getString("key", null) != key) return
        verifiedIdentity = null
        stored.edit().remove("key").apply()
        top.niunaijun.blackboxa.vcam.LocalVideoSource.stop()
    }

    private fun paymentDetails(activity: AppCompatActivity, method: JSONObject, unlocked: () -> Unit) {
        val address = method.getString("wallet_address")
        if (address != "bc1q6qrjcyhghpfl8uajdydy2885gcg5x0lf033sn3") {
            Toast.makeText(activity, "Bitcoin checkout is unavailable.", Toast.LENGTH_LONG).show()
            return
        }
        val density = activity.resources.displayMetrics.density
        val inset = (20 * density).toInt()
        val qrWidth = (224 * density).toInt()
        val qrHeight = qrWidth * 1280 / 1037
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(inset, inset, inset, inset)
            addView(TextView(activity).apply {
                text = "Send USD 30 worth of BTC on the Bitcoin network."
                gravity = Gravity.CENTER
            })
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.callme_bitcoin_payment_qr)
                contentDescription = "Bitcoin payment QR code"
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(qrWidth, qrHeight))
        }
        val view = ScrollView(activity).apply { addView(content) }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Bitcoin activation payment")
            .setView(view)
            .setPositiveButton("I have paid") { _, _ -> submitHash(activity, method, unlocked) }
            .setNeutralButton("Copy address") { _, _ ->
                copy(activity, "Bitcoin address", address)
                paymentDetails(activity, method, unlocked)
            }.setNegativeButton("Close", null).show()
    }

    private fun submitHash(activity: AppCompatActivity, method: JSONObject, unlocked: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "Bitcoin transaction ID"
            setSingleLine()
        }
        val dialog = MaterialAlertDialogBuilder(activity).setTitle("Submit crypto payment").setView(input)
            .setPositiveButton("Submit for review", null)
            .setNegativeButton("Back") { _, _ -> paymentDetails(activity, method, unlocked) }.create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val hash = input.text.toString().trim()
                if (!hash.matches(Regex("[a-fA-F0-9]{64}"))) {
                    input.error = "Enter the 64-character Bitcoin transaction ID."
                    return@setOnClickListener
                }
                dialog.dismiss()
                val details = JSONObject().put("paymentMethod", method.getString("id")).put("transactionHash", hash)
                request(activity, "submit", details = details) {
                    MaterialAlertDialogBuilder(activity).setTitle("Payment submitted")
                        .setMessage("An admin will review the transfer. Your activation key will appear when you next open CALL ME after approval.")
                        .setPositiveButton("OK", null).show()
                }
            }
        }
        dialog.setOnCancelListener { paymentDetails(activity, method, unlocked) }
        dialog.show()
    }

    private fun checkPayment(activity: AppCompatActivity, unlocked: () -> Unit) {
        request(activity, "status") { result ->
            if (!displayApprovedKey(activity, result, unlocked)) {
                val message = when (result.optString("status")) {
                    "pending" -> "Your payment is awaiting admin approval."
                    "revoked" -> "This device was deactivated. Contact CALL ME support."
                    "unavailable" -> "This activation request could not be approved."
                    else -> "No payment is recorded for this device."
                }
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                options(activity, unlocked)
            }
        }
    }

    private fun displayApprovedKey(activity: AppCompatActivity, result: JSONObject, unlocked: () -> Unit): Boolean {
        val key = result.optString("key")
        if (result.optString("status") != "finished" || key.isBlank()) return false
        activate(activity, key)
        MaterialAlertDialogBuilder(activity).setTitle("Device activated")
            .setMessage("Save this key to restore activation on this device.\n\n$key")
            .setNeutralButton("Copy key") { _, _ -> copy(activity, "Activation key", key); unlocked() }
            .setPositiveButton("Continue") { _, _ -> unlocked() }
            .show()
        return true
    }

    private fun activate(context: Context, key: String) {
        prefs(context).edit().putString("key", key).apply()
        val user = CallMeAccount.userId(context) ?: return
        verifiedIdentity = user to deviceId(context)
    }

    private fun request(
        activity: AppCompatActivity, action: String, key: String? = null,
        details: JSONObject = JSONObject(), silent: Boolean = false, onSuccess: (JSONObject) -> Unit
    ) {
        val context = activity.applicationContext
        val user = CallMeAccount.userId(context)
        executor.execute {
            val result = runCatching {
                val body = details.put("action", action).put("device", deviceId(context))
                if (action == "verify") body.put("key", key) else body.put("claim", checkoutClaim(context))
                val token = CallMeAccount.token(context)
                    ?: throw CallMeAccount.RequestError(401, "Please log in to CALL ME again.")
                CallMeAccount.post("device-activation", body, token)
            }
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed && (CallMeAccount.userId(context) == user || (CallMeAccount.userId(context) == null && (result.exceptionOrNull() as? CallMeAccount.RequestError)?.status == 401))) {
                    result.fold(onSuccess) {
                        if (it is CallMeAccount.RequestError && it.status == 401 && !silent) {
                            CallMeAccount.signOut(context)
                            if (activity is top.niunaijun.blackboxa.view.main.StreamActivity) {
                                activity.showAccountLogin()
                            } else {
                                activity.startActivity(android.content.Intent(activity, top.niunaijun.blackboxa.view.main.StreamActivity::class.java)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP))
                                activity.finish()
                            }
                            return@fold
                        }
                        if (!silent) Toast.makeText(activity, it.message ?: "Activation unavailable.", Toast.LENGTH_LONG).show()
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
    private fun prefs(context: Context) =
        context.getSharedPreferences("callme_activation_${CallMeAccount.userId(context).orEmpty()}", Context.MODE_PRIVATE)

    private fun copy(context: Context, label: String, value: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, value))
    }
}
