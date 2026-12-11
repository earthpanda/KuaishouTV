package com.dongpiandi.kuaishoutv

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dongpiandi.kuaishoutv.network.KUAISHOU_ORIGIN
import com.dongpiandi.kuaishoutv.network.KUAISHOU_UA
import com.dongpiandi.kuaishoutv.network.KuaishouSession
import com.dongpiandi.kuaishoutv.network.WebProfileCapture
import com.dongpiandi.kuaishoutv.network.readWebProfileProbe
import com.dongpiandi.kuaishoutv.network.webProfileScript
import com.dongpiandi.kuaishoutv.network.wwwProfileSessionKey
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class WebLoginActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var status: TextView
    private lateinit var switchSite: TextView
    private lateinit var transition: TextView
    private var onWww = false
    private var webReady = false
    private val login get() = (application as KuaishouTvApplication).login
    private val liveOrigin = "https://live.kuaishou.com/"
    private val ssoFallback get() = intent.getBooleanExtra(EXTRA_SSO_FALLBACK, false)
    private var lastStatusCookies: Pair<Map<String, String>, Map<String, String>>? = null
    private var verificationAttempts = 0
    private var navigation = 0L
    private var transitionStartedAt: Long? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        web = WebView(this)
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)
        onWww = savedInstanceState?.getBoolean("onWww") ?: true
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = KUAISHOU_UA
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme != "https"

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                webReady = false
                navigation++
            }

            override fun onPageFinished(view: WebView, url: String) {
                readKww(view) {
                    if (isDestroyed || view.url != url) return@readKww
                    webReady = supportedSite(url)
                    if (webReady) moveOrClick("focus")
                }
            }
        }
        status = TextView(this).apply {
            text = if (ssoFallback) "等待扫码…" else "方向键选中登录，按 OK 打开二维码"
            gravity = Gravity.CENTER
            setPadding(20, 14, 20, 14)
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF20232B.toInt())
        }
        switchSite = TextView(this).apply {
            text = siteSwitchLabel()
            gravity = Gravity.CENTER
            setPadding(20, 10, 20, 10)
            setTextColor(0xFFFFFFFF.toInt())
            isFocusable = true
            setOnClickListener {
                switchLoginSite()
            }
        }
        root.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(switchSite, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        transition = TextView(this).apply {
            text = "扫码成功，正在加载…"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF101010.toInt())
            isClickable = true
            visibility = View.GONE
        }
        setContentView(FrameLayout(this).apply {
            addView(root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(transition, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        })
        if (ssoFallback) showTransition() else web.requestFocus()
        web.loadUrl(if (onWww) KUAISHOU_ORIGIN else liveOrigin)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val verified = if (ssoFallback) {
                    withTimeoutOrNull(PROFILE_TIMEOUT_MS) { awaitVerifiedSession() } == true
                } else {
                    awaitVerifiedSession()
                }
                if (verified) {
                    cookies.flush()
                    setResult(RESULT_OK)
                } else {
                    Log.i("KuaishouLogin", "WebView SSO ended profile=false reason=timeout timeoutMs=$PROFILE_TIMEOUT_MS " +
                        "site=${if (onWww) "www" else "live"} webReady=$webReady checks=$verificationAttempts " +
                        "wwwLogin=${KuaishouSession.hasWwwLogin()} liveTicket=${KuaishouSession.hasLiveLogin()}")
                    setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_PROFILE_TIMEOUT, true))
                }
                finish()
            }
        }
    }

    private suspend fun awaitVerifiedSession(): Boolean {
        var sessionKey: String? = null
        var generation = 0L
        var renderedAt = 0L
        var capture = WebProfileCapture()
        while (true) {
            val started = transitionStartedAt
            if (started != null && android.os.SystemClock.elapsedRealtime() - started >= PROFILE_TIMEOUT_MS) return false
            if (webReady && isWwwPage()) {
                val cookies = KuaishouSession.wwwCookies()
                val key = wwwProfileSessionKey(cookies)
                if (key != null && key != sessionKey) {
                    sessionKey = key
                    generation++
                    renderedAt = 0L
                    capture = WebProfileCapture()
                }
                if (key != null) {
                    val probe = withTimeoutOrNull(1_400L) { readWwwProfile(cookies["userId"], generation) }
                    if (isWwwPage() && key == wwwProfileSessionKey(KuaishouSession.wwwCookies())) {
                        val saved = capture.accept(probe)
                        if (saved != null) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (renderedAt == 0L) {
                                renderedAt = now
                                showTransition()
                            }
                            val profile = saved.profile
                            if ((profile.id != null || now - renderedAt >= 3_500L) && login.saveWwwProfile(profile, key)) {
                                Log.i("KuaishouLogin", "WebView wwwLogin=true feed=false profile=true source=${saved.source} " +
                                    "nickname=true avatar=true publicId=${profile.id != null} userProfileHttp=${saved.apiStatus ?: "none"}")
                                return true
                            }
                        }
                    }
                }
            } else if (webReady && supportedSite(web.url) && KuaishouSession.hasLiveLogin()) {
                val snapshot = loginCookieSnapshot(KUAISHOU_ORIGIN) to loginCookieSnapshot(liveOrigin)
                if (lastStatusCookies != snapshot) {
                    lastStatusCookies = snapshot
                    verificationAttempts = 0
                }
                if (verificationAttempts < 2) {
                    verificationAttempts++
                    if (login.verifySession()) {
                        showTransition()
                        return true
                    }
                }
                delay(3_250L)
            }
            delay(750L)
        }
    }

    private fun isWwwPage(): Boolean {
        val uri = android.net.Uri.parse(web.url.orEmpty())
        return uri.scheme == "https" && uri.host == "www.kuaishou.com" && uri.port in listOf(-1, 443)
    }

    private suspend fun readWwwProfile(accountId: String?, generation: Long) =
        suspendCancellableCoroutine { continuation ->
            val page = navigation
            web.evaluateJavascript(webProfileScript(accountId, generation)) { raw ->
                if (continuation.isActive) {
                    continuation.resume(if (page == navigation && isWwwPage()) readWebProfileProbe(raw) else null)
                }
            }
        }

    private fun loginCookieSnapshot(origin: String) = KuaishouSession.cookiesAt(origin).filterKeys {
        it == "passToken" || it == "userId" || it.endsWith("_st")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("onWww", onWww)
        super.onSaveInstanceState(outState)
    }

    private fun siteSwitchLabel() =
        if (onWww) "切换到快手直播站登录" else "切换到快手短视频站登录"

    private fun showTransition() {
        // Preserve the browser viewport for the account DOM probe while covering every web pixel.
        if (transitionStartedAt == null) transitionStartedAt = android.os.SystemClock.elapsedRealtime()
        transition.visibility = View.VISIBLE
        web.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        web.isFocusable = false
    }

    private fun switchLoginSite() {
        if (transition.isShown) return
        onWww = !onWww
        switchSite.text = siteSwitchLabel()
        status.text = "方向键选中登录，按 OK 打开二维码"
        web.requestFocus()
        web.loadUrl(if (onWww) KUAISHOU_ORIGIN else liveOrigin)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (transition.isShown && event.keyCode != KeyEvent.KEYCODE_BACK) return true
        val command = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> "previous"
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> "next"
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "click"
            KeyEvent.KEYCODE_MENU -> "switch"
            else -> return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (command == "switch") switchLoginSite()
            else if (switchSite.hasFocus() && command == "click") switchSite.performClick()
            else moveOrClick(command)
        }
        return true
    }

    private fun supportedSite(url: String?): Boolean =
        android.net.Uri.parse(url.orEmpty()).host in setOf("www.kuaishou.com", "live.kuaishou.com")

    private fun moveOrClick(command: String) {
        if (transition.isShown || !webReady || !supportedSite(web.url)) return
        web.requestFocus()
        web.evaluateJavascript(
            """(() => {
              const command = '$command';
              const label = (el) => (el.getAttribute('aria-label') || el.textContent || '').trim();
              const login = (el) => /^(登录|立即登录|扫码登录|刷新二维码|重新获取)$/.test(label(el));
              const visible = (el) => {
                const rect = el.getBoundingClientRect();
                const style = getComputedStyle(el);
                return rect.width > 0 && rect.height > 0 &&
                  style.visibility === 'visible' && style.display !== 'none' &&
                  !el.closest('[aria-hidden="true"], [inert]') && !el.disabled;
              };
              const controls = [...document.querySelectorAll('a[href],button,[role=button],input')];
              const loginLabels = [...document.querySelectorAll('span,div')].filter(
                el => !el.childElementCount && login(el));
              const preferred = loginLabels.map(el => el.closest('button,a,[role=button]') || el);
              const items = [...new Set([...preferred, ...controls.filter(login), ...controls])].filter(visible);
              if (!items.length) return 'empty';
              const styleId = 'ks-tv-login-focus';
              if (!document.getElementById(styleId)) {
                const style = document.createElement('style');
                style.id = styleId;
                style.textContent = '[data-ks-tv-focus] {outline: 3px solid #ffd160 !important; outline-offset: 3px !important}';
                document.head.appendChild(style);
              }
              const old = document.querySelector('[data-ks-tv-focus]');
              const index = items.indexOf(old);
              const next = index < 0 ? 0 : command === 'next' ? (index + 1) % items.length :
                command === 'previous' ? (index + items.length - 1) % items.length : index;
              const item = items[next];
              old?.removeAttribute('data-ks-tv-focus');
              item.setAttribute('tabindex', '0');
              item.setAttribute('data-ks-tv-focus', '');
              item.focus({preventScroll:true});
              item.scrollIntoView({block:'nearest',inline:'nearest'});
              if (command !== 'click') return 'focused';
              const loginControl = login(item);
              item.click();
              return loginControl ? 'login' : 'clicked';
            })()""".trimIndent(),
        ) { result ->
            if (isFinishing || isDestroyed || command != "click") return@evaluateJavascript
            val activated = result == "\"login\"" || result == "\"clicked\""
            Log.i("KuaishouLogin", "WebView remote OK activated=$activated loginControl=${result == "\"login\""}")
            if (result == "\"login\"" && !transition.isShown) status.text = "等待扫码…"
        }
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

    internal companion object {
        const val EXTRA_SSO_FALLBACK = "com.earthpanda.kuaishoutv.SSO_FALLBACK"
        const val EXTRA_PROFILE_TIMEOUT = "com.earthpanda.kuaishoutv.PROFILE_TIMEOUT"
        private const val PROFILE_TIMEOUT_MS = 20_000L
    }
}
