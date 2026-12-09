package top.niunaijun.blackboxa.view.main

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackboxa.BuildConfig
import top.niunaijun.blackboxa.data.CallMeAccount
import top.niunaijun.blackboxa.databinding.ActivityAdminDashboardBinding
import top.niunaijun.blackboxa.view.base.BaseActivity

class AdminDashboardActivity : BaseActivity() {
    private lateinit var binding: ActivityAdminDashboardBinding
    private val backend = Uri.parse(BuildConfig.BACKEND_BASE_URL)
    private val dashboard = backend.buildUpon().encodedPath("/admin").clearQuery().fragment(null).build()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAdminDashboardBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.adminRetry.setOnClickListener { openDashboard() }
        binding.adminSignOut.setOnClickListener { signOut() }

        binding.adminWeb.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.adminWeb, false)
        binding.adminWeb.webChromeClient = WebChromeClient()
        binding.adminWeb.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return true
                val url = request.url
                if (url.scheme != "https" || url.host != dashboard.host || url.port != dashboard.port) return true
                val path = url.path?.trimEnd('/')
                if (path == "/admin/login") signOut()
                return path != "/admin"
            }

            override fun onPageFinished(view: WebView, url: String) {
                binding.adminProgress.isVisible = false
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showLoadError()
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (!request.isForMainFrame) return
                if (response.statusCode == 401 || response.statusCode == 403) signOut() else showLoadError()
            }
        }
        openDashboard()
    }

    private fun openDashboard() {
        if (!CallMeAccount.isAdmin(this)) {
            signOut()
            return
        }
        binding.adminError.isVisible = false
        binding.adminProgress.isVisible = true
        lifecycleScope.launch {
            val session = withContext(Dispatchers.IO) {
                runCatching { CallMeAccount.adminSessionCookie(applicationContext) }
            }
            if (isFinishing) return@launch
            session.fold({ cookie ->
                CookieManager.getInstance().setCookie(dashboard.toString(), cookie) { accepted ->
                    if (isFinishing || isDestroyed) return@setCookie
                    if (accepted) {
                        binding.adminWeb.isVisible = true
                        binding.adminWeb.loadUrl(dashboard.toString())
                    } else showLoadError()
                }
            }, { error ->
                when ((error as? CallMeAccount.RequestError)?.status) {
                    401, 403 -> signOut()
                    else -> showLoadError()
                }
            })
        }
    }

    private fun showLoadError() {
        binding.adminWeb.isVisible = false
        binding.adminProgress.isVisible = false
        binding.adminError.isVisible = true
    }

    private fun signOut() {
        if (isFinishing) return
        CookieManager.getInstance().setCookie(dashboard.toString(),
            "${CallMeAccount.ADMIN_COOKIE}=; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=0")
        CallMeAccount.signOut(this)
        startActivity(Intent(this, StreamActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    override fun onDestroy() {
        binding.root.removeView(binding.adminWeb)
        binding.adminWeb.destroy()
        super.onDestroy()
    }
}
