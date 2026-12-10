package com.dongpiandi.kuaishoutv

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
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
    private lateinit var status: TextView
    private lateinit var switchSite: TextView
    private var onWww = false
    private var webReady = false
    private var liveSessionUnverified = false
    private var resettingSession = false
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
        val hadLiveSession = KuaishouSession.hasLiveLogin()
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
            }

            override fun onPageFinished(view: WebView, url: String) {
                webReady = supportedSite(url)
                readKww(view)
                if (webReady) moveOrClick("focus")
            }
        }
        status = TextView(this).apply {
            text = "方向键选中登录，按 OK 打开二维码"
            gravity = Gravity.CENTER
            setPadding(20, 14, 20, 14)
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF20232B.toInt())
        }
        switchSite = TextView(this).apply {
            text = "切换到快手短视频站登录"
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
        setContentView(root)
        web.requestFocus()
        web.loadUrl(liveOrigin)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    if (!resettingSession && KuaishouSession.hasLiveLogin()) {
                        if (login.verifySession()) {
                            cookies.flush()
                            setResult(RESULT_OK)
                            finish()
                            break
                        }
                        if (hadLiveSession && status.text != "等待扫码…") {
                            liveSessionUnverified = true
                            status.text = "按 OK 重新打开扫码登录"
                        }
                    }
                    delay(if (liveSessionUnverified) 4_000 else 1_500)
                }
            }
        }
    }

    private fun switchLoginSite() {
        onWww = !onWww
        switchSite.text = if (onWww) "切换到快手直播站登录" else "切换到快手短视频站登录"
        status.text = "方向键选中登录，按 OK 打开二维码"
        web.requestFocus()
        web.loadUrl(if (onWww) KUAISHOU_ORIGIN else liveOrigin)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val command = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> "previous"
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> "next"
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "click"
            KeyEvent.KEYCODE_MENU -> "switch"
            else -> return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (command == "switch") switchLoginSite()
            else if (command == "click" && liveSessionUnverified) restartSiteLogin()
            else if (switchSite.hasFocus() && command == "click") switchSite.performClick()
            else moveOrClick(command)
        }
        return true
    }

    private fun supportedSite(url: String?): Boolean =
        android.net.Uri.parse(url.orEmpty()).host in setOf("www.kuaishou.com", "live.kuaishou.com")

    private fun restartSiteLogin() {
        if (resettingSession) return
        resettingSession = true
        lifecycleScope.launch {
            try {
                login.clear()
                liveSessionUnverified = false
                onWww = false
                status.text = "方向键选中登录，按 OK 打开二维码"
                switchSite.text = "切换到快手短视频站登录"
                web.loadUrl(liveOrigin)
            } finally {
                resettingSession = false
            }
        }
    }

    private fun moveOrClick(command: String) {
        if (!webReady || !supportedSite(web.url)) return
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
            if (result == "\"login\"") status.text = "等待扫码…"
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
}
