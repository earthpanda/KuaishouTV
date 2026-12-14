package com.dongpiandi.kuaishoutv.network

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

internal object KuaishouSession {
    private const val LIVE = "https://live.kuaishou.com/"
    private val handler = Handler(Looper.getMainLooper())
    private var warming = false
    private val callbacks = mutableListOf<() -> Unit>()

    @SuppressLint("SetJavaScriptEnabled")
    fun warmup(activity: Activity, onReady: () -> Unit = {}) {
        if (hasVisitorCookies()) {
            onReady()
            return
        }
        callbacks.add(onReady)
        if (warming) return
        val root = activity.window.decorView as? FrameLayout
        val owner = activity as? LifecycleOwner
        warming = true

        fun complete() {
            warming = false
            val waiting = callbacks.toList()
            callbacks.clear()
            waiting.forEach { it() }
        }

        fun attempt(number: Int) {
            if (root == null || activity.isFinishing || activity.isDestroyed) {
                complete()
                return
            }
            val manager = CookieManager.getInstance()
            val web = try {
                WebView(activity)
            } catch (error: Exception) {
                Log.w("KuaishouSession", "warmup create attempt=$number ${error.javaClass.simpleName}")
                if (number < 2) handler.postDelayed({ attempt(number + 1) }, 500) else complete()
                return
            }
            val holder = FrameLayout(activity).apply { alpha = 0f; isFocusable = false }
            var finished = false
            lateinit var poll: Runnable
            lateinit var lifecycleObserver: DefaultLifecycleObserver
            fun finish(retry: Boolean) {
                if (finished) return
                finished = true
                handler.removeCallbacks(poll)
                owner?.lifecycle?.removeObserver(lifecycleObserver)
                holder.removeView(web)
                root.removeView(holder)
                web.stopLoading()
                web.destroy()
                manager.flush()
                Log.i("KuaishouSession", "warmup attempt=$number ready=${hasVisitorCookies()} names=${wwwCookies().keys}")
                if (retry && number < 2) handler.postDelayed({ attempt(number + 1) }, 500) else complete()
            }
            val started = android.os.SystemClock.elapsedRealtime()
            poll = object : Runnable {
                override fun run() {
                    when {
                        hasVisitorCookies() -> finish(false)
                        android.os.SystemClock.elapsedRealtime() - started >= 7_000 -> finish(true)
                        else -> handler.postDelayed(this, 500)
                    }
                }
            }
            lifecycleObserver = object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) = finish(false)
            }
            owner?.lifecycle?.addObserver(lifecycleObserver)
            manager.setAcceptCookie(true)
            manager.setAcceptThirdPartyCookies(web, true)
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            web.settings.databaseEnabled = true
            web.settings.userAgentString = KUAISHOU_UA
            web.webViewClient = WebViewClient()
            holder.addView(web, FrameLayout.LayoutParams(1, 1))
            root.addView(holder, FrameLayout.LayoutParams(1, 1))
            web.loadUrl(KUAISHOU_ORIGIN)
            handler.postDelayed(poll, 500)
        }
        attempt(1)
    }

    private fun hasVisitorCookies(): Boolean {
        val names = wwwCookies().keys
        return "did" in names && names.any { it in setOf("kwfv1", "kwscode", "kwssectoken") }
    }

    fun liveCookieHeader(url: String): String = (wwwCookies().filterKeys {
        it in setOf("did", "kwfv1", "kwscode", "kwssectoken")
    } + cookiesAt(url)).entries.joinToString("; ") { (name, value) -> "$name=$value" }

    fun networkState(context: Context): String {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val online = manager?.activeNetwork?.let { manager.getNetworkCapabilities(it) }?.hasCapability(
            android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET,
        ) == true
        return if (online) "online" else "offline"
    }

    /** 清掉 WebView 里的快手 cookie，下次预热会生成新的 did（换 IP 后自愈用）。 */
    fun resetCookies() {
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
    }

    fun wwwCookieHeader(): String = CookieManager.getInstance().getCookie(KUAISHOU_ORIGIN).orEmpty()

    fun wwwCookies(): Map<String, String> = cookiesAt(KUAISHOU_ORIGIN)

    fun cookiesAt(url: String): Map<String, String> = CookieManager.getInstance().getCookie(url).orEmpty()
        .split(';').mapNotNull { entry ->
            val pair = entry.trim().split('=', limit = 2)
            if (pair.size == 2 && pair[1].isNotBlank()) pair[0] to pair[1] else null
        }.toMap()

    fun hasWwwLogin(sid: String = KuaishouLoginSite.WEB.sid): Boolean =
        wwwCookies().keys.any {
            it in setOf("passToken", "${sid}_st", "kuaishou.server.webday7_st", "kuaishou.server.web_st", "kuaishou.web.cp.api_st")
        }

    fun hasLiveLogin(): Boolean = "kuaishou.live.web_st" in cookiesAt(LIVE)
}
