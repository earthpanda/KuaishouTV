package com.dongpiandi.kuaishoutv

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dongpiandi.kuaishoutv.network.KUAISHOU_ORIGIN
import com.dongpiandi.kuaishoutv.network.KUAISHOU_UA
import com.dongpiandi.kuaishoutv.network.KuaishouSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class WebLoginActivity : ComponentActivity() {
    private lateinit var web: WebView
    private var onWww = false
    private var finishingLogin = false
    private val login get() = (application as KuaishouTvApplication).login
    private val liveOrigin = "https://live.kuaishou.com/"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        web = WebView(this)
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = KUAISHOU_UA
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                readKww(view)
            }
        }
        val action = TextView(this).apply {
            text = "按 OK 打开快手登录，再用手机扫码 · 返回键退出"
            gravity = Gravity.CENTER
            setPadding(20, 14, 20, 14)
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF20232B.toInt())
            isFocusable = true
            setOnClickListener { openSiteLogin() }
        }
        val switchSite = TextView(this).apply {
            text = "切换到快手短视频站登录"
            gravity = Gravity.CENTER
            setPadding(20, 10, 20, 10)
            setTextColor(0xFFFFFFFF.toInt())
            isFocusable = true
            setOnClickListener {
                onWww = true
                action.text = "在短视频站按 OK 打开登录，再用手机扫码"
                action.requestFocus()
                web.loadUrl(KUAISHOU_ORIGIN)
            }
        }
        root.addView(action, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(switchSite, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        action.requestFocus()
        web.loadUrl(liveOrigin)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (!finishingLogin) {
                    val host = android.net.Uri.parse(web.url.orEmpty()).host
                    if (KuaishouSession.hasWwwLogin()) {
                        finishingLogin = true
                        readKww(web) {
                            cookies.flush()
                            lifecycleScope.launch {
                                action.text = "正在验证关注流与账号资料…"
                                if (login.verifySession()) {
                                    setResult(RESULT_OK)
                                    finish()
                                } else {
                                    action.text = "快手未返回关注流或账号资料 · 按返回键退出"
                                }
                            }
                        }
                    } else if (!onWww && host == "live.kuaishou.com" && KuaishouSession.hasLiveLogin()) {
                        onWww = true
                        action.text = "直播站已登录，正在同步短视频站会话 · 按 OK 打开登录"
                        readKww(web) {
                            cookies.flush()
                            android.util.Log.i("KuaishouLogin", "WebView liveLogin=true wwwLogin=false, opening www")
                            web.loadUrl(KUAISHOU_ORIGIN)
                        }
                    }
                    delay(1_000)
                }
            }
        }
    }

    private fun openSiteLogin() {
        if (android.net.Uri.parse(web.url.orEmpty()).host !in setOf("www.kuaishou.com", "live.kuaishou.com")) return
        web.evaluateJavascript(
            """(() => {
              const items = document.querySelectorAll('button,a,[role=button],span,div');
              for (const el of items) {
                if (el.childElementCount === 0 && /^(登录|立即登录)$/.test(el.textContent.trim()) &&
                    el.getClientRects().length) {
                  el.click(); return true;
                }
              }
              if (location.hostname === 'www.kuaishou.com') {
                for (const el of items) {
                  if (el.childElementCount === 0 && /^(登录即可享受|关注)$/.test(el.textContent.trim()) &&
                      el.getClientRects().length) {
                    el.click(); return true;
                  }
                }
              }
              return false;
            })()""".trimIndent(),
        ) { opened -> if (opened != "true") web.requestFocus() }
    }

    // Mirror the collected Simple Live implementation. Keep existing cookies and their WebView expiry.
    private fun readKww(view: WebView, onSaved: () -> Unit = {}) {
        val host = android.net.Uri.parse(view.url.orEmpty()).host
        if (host !in setOf("www.kuaishou.com", "live.kuaishou.com")) {
            onSaved()
            return
        }
        val origin = "https://$host/"
        view.evaluateJavascript("window.localStorage.getItem('kwfv1') || ''") { raw ->
            if (isDestroyed) return@evaluateJavascript
            val kww = runCatching { (Json.parseToJsonElement(raw) as? JsonPrimitive)?.contentOrNull }.getOrNull()
            val existing = KuaishouSession.cookiesAt(origin)
            if (!kww.isNullOrBlank() && "kwfv1" !in existing) {
                val encoded = android.net.Uri.encode(kww)
                CookieManager.getInstance().setCookie(origin, "kwfv1=$encoded; Path=/; Secure") {
                    android.util.Log.i("KuaishouLogin", "WebView merged kwfv1 host=$host accepted=$it")
                    onSaved()
                }
            } else onSaved()
        }
    }

    override fun onDestroy() {
        (web.parent as? LinearLayout)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}
