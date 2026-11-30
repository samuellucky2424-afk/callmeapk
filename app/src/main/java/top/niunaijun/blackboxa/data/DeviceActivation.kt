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
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

internal object DeviceActivation {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var verifiedIdentity: Pair<String, String>? = null

    fun isActive(context: Context) = verifiedIdentity?.let { it.first == CallMeAccount.userId(context) && it.second == deviceId(context) } == true

    fun withAccess(activity: AppCompatActivity, unlocked: () -> Unit) {
        val key = prefs(activity).getString("key", null)
        when {
            isActive(activity) -> unlocked()
            key != null -> verify(activity, key, unlocked)
            else -> options(activity, unlocked)
        }
    }

    fun checkOnOpen(activity: AppCompatActivity) {
        val stored = prefs(activity)
        if (CallMeAccount.userId(activity) == null || stored.contains("key") || !stored.contains("claim")) return
        request(activity, "status", silent = true) { result ->
            if (!prefs(activity).contains("key")) displayApprovedKey(activity, result) {}
        }
    }

    private fun options(activity: AppCompatActivity, unlocked: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Activate CALL ME")
            .setMessage("A one-time USD 30 crypto purchase activates uploads and app cloning on this device.")
            .setPositiveButton("Crypto checkout") { _, _ ->
                request(activity, "methods") { choosePaymentMethod(activity, it, unlocked) }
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

    private fun choosePaymentMethod(activity: AppCompatActivity, result: JSONObject, unlocked: () -> Unit) {
        val methods = result.optJSONArray("methods")
        if (methods == null || methods.length() == 0) {
            Toast.makeText(activity, "There are no active crypto payment methods.", Toast.LENGTH_LONG).show()
            return
        }
        val choices = List(methods.length()) { methods.getJSONObject(it) }
        val labels = choices.map { "${it.getString("crypto_currency")} ? ${it.getString("network")}" }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Choose a crypto network")
            .setItems(labels.toTypedArray()) { _, index -> paymentDetails(activity, choices[index], unlocked) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun paymentDetails(activity: AppCompatActivity, method: JSONObject, unlocked: () -> Unit) {
        val address = method.getString("wallet_address")
        val currency = method.getString("crypto_currency").uppercase()
        val network = method.getString("network")
        val instructions = method.optString("instructions").takeIf { it.isNotBlank() && it != "null" }
        val message = buildString {
            append("Send USD 30 worth of $currency on $network to:\n\n$address")
            if (instructions != null) append("\n\n$instructions")
            append("\n\nAfter sending, submit the transaction hash for admin review.")
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Manual crypto payment")
            .setMessage(message)
            .setPositiveButton("Submit transaction") { _, _ -> submitHash(activity, method, unlocked) }
            .setNeutralButton("Copy address") { _, _ ->
                copy(activity, "Payment address", address)
                paymentDetails(activity, method, unlocked)
            }.setNegativeButton("Close", null).show()
    }

    private fun submitHash(activity: AppCompatActivity, method: JSONObject, unlocked: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "Transaction hash"
            setSingleLine()
        }
        val dialog = MaterialAlertDialogBuilder(activity).setTitle("Submit crypto payment").setView(input)
            .setPositiveButton("Submit", null).setNegativeButton("Back", null).create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val hash = input.text.toString().trim()
                if (hash.isBlank()) {
                    input.error = "Enter the transaction hash."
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
        executor.execute {
            val result = runCatching {
                val body = details.put("action", action).put("device", deviceId(context))
                if (action == "verify") body.put("key", key) else body.put("claim", checkoutClaim(context))
                val token = CallMeAccount.token(context)
                    ?: throw CallMeAccount.RequestError(401, "Please log in to CALL ME again.")
                CallMeAccount.post("device-activation", body, token)
            }
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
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
