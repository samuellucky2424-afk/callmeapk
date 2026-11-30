package top.niunaijun.blackboxa.view.main

import android.os.Bundle
import top.niunaijun.blackboxa.data.CallMeAccount
import top.niunaijun.blackboxa.databinding.ActivityCallMeAuthBinding
import top.niunaijun.blackboxa.view.base.BaseActivity

class CallMeAuthActivity : BaseActivity() {
    private lateinit var binding: ActivityCallMeAuthBinding
    private var signup = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCallMeAuthBinding.inflate(layoutInflater)
        setContentView(binding.root)
        signup = savedInstanceState?.getBoolean("signup") ?: false
        updateMode()
        binding.authSwitch.setOnClickListener {
            signup = !signup
            binding.authStatus.text = ""
            updateMode()
        }
        binding.authSubmit.setOnClickListener { submit() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("signup", signup)
        super.onSaveInstanceState(outState)
    }

    private fun updateMode() {
        binding.authTitle.text = if (signup) "Create your account" else "Log in to CALL ME"
        binding.authSubmit.text = if (signup) "Sign up" else "Log in"
        binding.authSwitch.text = if (signup) "Already have an account? Log in" else "Create an account"
    }

    private fun submit() {
        val email = binding.authEmail.text.toString().trim()
        val password = binding.authPassword.text.toString()
        if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches() || password.isEmpty()) {
            binding.authStatus.text = "Enter a valid email and password."
            return
        }
        val action = if (signup) "signup" else "login"
        binding.authSubmit.isEnabled = false
        binding.authSwitch.isEnabled = false
        binding.authStatus.text = if (signup) "Creating account…" else "Signing in…"
        Thread {
            val result = runCatching { CallMeAccount.signIn(applicationContext, action, email, password) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.authSubmit.isEnabled = true
                binding.authSwitch.isEnabled = true
                result.fold({ signedIn ->
                    if (signedIn) {
                        setResult(RESULT_OK)
                        finish()
                    } else {
                        signup = false
                        binding.authPassword.text.clear()
                        updateMode()
                        binding.authStatus.text = "Check your inbox to confirm your email, then log in."
                    }
                }, { error ->
                    binding.authStatus.text = (error as? CallMeAccount.RequestError)?.message
                        ?: "Could not connect. Try again shortly."
                })
            }
        }.start()
    }
}
