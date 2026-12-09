package com.dongpiandi.kuaishoutv

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.dongpiandi.kuaishoutv.network.KUAISHOU_UA
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull

class FollowActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private lateinit var overlay: LinearLayout
    private lateinit var status: TextView
    private lateinit var retry: Button
    private lateinit var cursor: View
    private var web: WebView? = null
    private var failed = false
    private var returnedAfterRedirect = false
    private var openingAlias = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        status = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 22f
        }
        retry = Button(this).apply {
            text = "重试"
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { loadFollow() }
        }
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            addView(status)
            addView(retry)
        }
        cursor = View(this).apply {
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(3), 0xFFFFCC66.toInt())
            }
        }
        root.addView(cursor, FrameLayout.LayoutParams(dp(36), dp(36)))
        root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
        loadFollow()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.apply {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadFollow() {
        failed = false
        returnedAfterRedirect = false
        openingAlias = true
        status.text = "正在打开快手关注…"
        overlay.visibility = View.VISIBLE
        retry.visibility = View.GONE
        cursor.visibility = View.GONE
        val page = web ?: WebView(this).also {
            web = it
            root.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            it.settings.javaScriptEnabled = true
            it.settings.domStorageEnabled = true
            it.settings.userAgentString = KUAISHOU_UA
            it.settings.allowFileAccess = false
            it.settings.allowContentAccess = false
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(it, true)
            }
            it.webViewClient = followClient
        }
        page.isFocusable = false
        Log.i(TAG, "open /follow")
        page.loadUrl(FOLLOW_URL)
    }

    private val followClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.url.scheme != "https"

        override fun onPageFinished(view: WebView, url: String) {
            if (view !== web || failed) return
            val uri = android.net.Uri.parse(url)
            Log.i(TAG, "loaded host=${uri.host} path=${uri.path}")
            if (uri.path == "/404") {
                if (openCanonicalFollow(view, uri)) return
                loadFailed("网页不存在")
                return
            }
            openingAlias = false
            overlay.visibility = View.GONE
            view.isFocusable = true
            view.requestFocus()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (view !== web || failed || openingAlias || returnedAfterRedirect) return
            val uri = android.net.Uri.parse(url)
            if (uri.host == "www.kuaishou.com" && uri.path in HOME_PATHS) {
                returnedAfterRedirect = true
                view.postDelayed({
                    if (view === web && view.url == url && !failed) {
                        Log.i(TAG, "return to /myFollow after site navigation")
                        view.loadUrl(CANONICAL_FOLLOW_URL)
                    }
                }, 1_000L)
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (view === web && request.isForMainFrame) loadFailed("网络错误 ${error.errorCode}")
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (view !== web || !request.isForMainFrame) return
            if (response.statusCode == 404 && openCanonicalFollow(view, request.url)) return
            loadFailed("HTTP ${response.statusCode}")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === web) {
                destroyPage()
                loadFailed("网页进程已退出")
            }
            return true
        }
    }

    private fun openCanonicalFollow(view: WebView, uri: android.net.Uri): Boolean {
        if (!openingAlias || uri.host != "www.kuaishou.com" || uri.path !in FOLLOW_ALIAS_PATHS) return false
        openingAlias = false
        Log.i(TAG, "redirect /follow 404 -> /myFollow")
        view.post {
            if (view === web && !failed) view.loadUrl(CANONICAL_FOLLOW_URL)
        }
        return true
    }

    private fun loadFailed(reason: String) {
        if (failed) return
        failed = true
        Log.w(TAG, "load failed $reason")
        cursor.visibility = View.GONE
        web?.isFocusable = false
        status.text = "关注页加载失败（$reason）"
        overlay.visibility = View.VISIBLE
        retry.visibility = View.VISIBLE
        retry.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val page = web
        val key = event.keyCode
        if (key !in REMOTE_KEYS) return super.dispatchKeyEvent(event)
        if (event.action != KeyEvent.ACTION_DOWN) return true
        val ok = key in OK_KEYS
        if (failed && ok && event.repeatCount == 0) {
            retry.performClick()
        } else if (page != null && overlay.visibility != View.VISIBLE) {
            when (key) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    cursor.visibility = View.GONE
                    val down = key == KeyEvent.KEYCODE_DPAD_DOWN
                    val moved = if (down) page.pageDown(false) else page.pageUp(false)
                    Log.i(TAG, "scroll ${if (down) "down" else "up"} moved=$moved")
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> selectTarget(page, -1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> selectTarget(page, 1)
                else -> if (event.repeatCount == 0) {
                    if (cursor.visibility == View.VISIBLE) tapTarget(page) else selectTarget(page, 0)
                }
            }
        }
        return true
    }

    private fun selectTarget(page: WebView, direction: Int) {
        page.evaluateJavascript(
            """(() => {
              const visible = (el) => {
                const r = el.getBoundingClientRect();
                return r.width > 8 && r.height > 8 && r.left >= 0 && r.top >= 0 &&
                  r.right <= innerWidth && r.bottom <= innerHeight &&
                  el.contains(document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2));
              };
              const onFollow = ['/follow', '/myFollow'].includes(location.pathname);
              const cards = onFollow ? [...document.querySelectorAll('.video-card-main .card-link')] : [];
              const followLinks = onFollow ? [] : [...document.querySelectorAll('a[href]')].filter(el =>
                el.textContent.trim() === '我的关注' || new URL(el.href).pathname === '/myFollow');
              const controls = [...document.querySelectorAll('a[href], button, input, [role=button], video, [tabindex]')];
              const labels = [...document.querySelectorAll('div, span')].filter(el =>
                el.childElementCount === 0 && /^(登录|立即登录|刷新二维码|知道了|我的关注)$/.test(el.textContent.trim()));
              const targets = [...new Set([...cards, ...followLinks, ...labels, ...controls])].filter(visible);
              if (targets.length === 0) return [.5, .5];
              const prior = targets.indexOf(window.__ksTvRemoteTarget);
              const index = prior < 0 ? ($direction < 0 ? targets.length - 1 : 0) :
                (prior + $direction + targets.length) % targets.length;
              const focused = document.activeElement;
              const current = $direction === 0 && targets.includes(focused) ? focused : targets[index];
              window.__ksTvRemoteTarget = current;
              const r = current.getBoundingClientRect();
              return [(r.left + r.width / 2) / innerWidth, (r.top + r.height / 2) / innerHeight];
            })()""".trimIndent(),
        ) { value ->
            if (page !== web || overlay.visibility == View.VISIBLE) return@evaluateJavascript
            val point = runCatching { Json.parseToJsonElement(value) as? JsonArray }.getOrNull()
            val x = (point?.getOrNull(0) as? JsonPrimitive)?.floatOrNull ?: return@evaluateJavascript
            val y = (point.getOrNull(1) as? JsonPrimitive)?.floatOrNull ?: return@evaluateJavascript
            cursor.x = x * page.width - cursor.width / 2f
            cursor.y = y * page.height - cursor.height / 2f
            cursor.visibility = View.VISIBLE
            if (direction == 0) tapTarget(page)
        }
    }

    private fun tapTarget(page: WebView) {
        val x = cursor.x + cursor.width / 2f
        val y = cursor.y + cursor.height / 2f
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val tap = MotionEvent.obtain(now, now, action, x, y, 0)
            page.dispatchTouchEvent(tap)
            tap.recycle()
        }
        Log.i(TAG, "remote click")
    }

    override fun onResume() {
        super.onResume()
        web?.onResume()
    }

    override fun onPause() {
        web?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        destroyPage()
        super.onDestroy()
    }

    private fun destroyPage() {
        web?.let {
            root.removeView(it)
            it.destroy()
        }
        web = null
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val TAG = "KuaishouFollowWeb"
        // /follow 会被快手重定向到 /404；关注页真实路径是 /myFollow（本机 curl 实测 200 无跳转）
    const val FOLLOW_URL = "https://www.kuaishou.com/myFollow"
        const val CANONICAL_FOLLOW_URL = "https://www.kuaishou.com/myFollow"
        val FOLLOW_ALIAS_PATHS = setOf("/follow", "/404")
        val HOME_PATHS = setOf("/", "/new-reco", "/home")
        val OK_KEYS = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
        val REMOTE_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
        ) + OK_KEYS
    }
}
