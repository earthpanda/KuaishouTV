package com.dongpiandi.kuaishoutv

import android.graphics.BitmapFactory
import android.os.Bundle
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.dongpiandi.kuaishoutv.network.KuaishouLogin
import com.dongpiandi.kuaishoutv.network.KuaishouQrExpiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 扫码登录页（全程设备内，不依赖电脑）：
 * 出二维码 → 等待扫码 → 等待手机确认 → 换票（含 SSO）→ 校验本人资料。
 * 二维码过期会自动重新出图（最多 5 轮），成功后自动返回。
 */
class LoginActivity : ComponentActivity() {

    private lateinit var qrImage: ImageView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private val login by lazy { (application as KuaishouTvApplication).login }
    private val webLogin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) succeed()
        else {
            job = lifecycleScope.launch {
                if (fallbackNeedsCleanup) {
                    try {
                        login.clear(preservePublicIdentity = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("KuaishouLogin", "SSO cleanup failed type=${error.javaClass.simpleName}")
                    }
                }
                fallbackOpen = false
                fallbackNeedsCleanup = false
                status.text = if (result.data?.getBooleanExtra(WebLoginActivity.EXTRA_PROFILE_TIMEOUT, false) == true)
                    "资料加载超时，请重新扫码或使用网页登录" else "登录未完成，请重新扫码"
                hint.text = "按 OK 重新获取二维码"
                hint.requestFocus()
            }
        }
    }
    private var fallbackOpen = false
    private var fallbackNeedsCleanup = false
    private var job: Job? = null
    private var rounds = 0
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF101010.toInt())
            setPadding(80, 60, 80, 60)
        }
        root.addView(TextView(this).apply {
            text = "用快手 App 扫码登录"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 24f
        })
        qrImage = ImageView(this).apply { setBackgroundColor(0xFFFFFFFF.toInt()); setPadding(16, 16, 16, 16) }
        root.addView(qrImage, LinearLayout.LayoutParams(420, 420).apply { topMargin = 32; bottomMargin = 28 })
        status = TextView(this).apply {
            text = "正在获取二维码…"
            setTextColor(0xFFCCCCCC.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
        }
        root.addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        hint = TextView(this).apply {
            text = "遥控器：按 OK 重新获取二维码 · 按返回键退出"
            setTextColor(0xFF888888.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 0)
            isFocusable = true
            setOnClickListener { restart() }
        }
        root.addView(hint, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val webButton = TextView(this).apply {
            text = "使用快手网页登录"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            gravity = Gravity.CENTER
            isFocusable = true
            setPadding(0, 16, 0, 16)
            alpha = 0.7f
            setOnFocusChangeListener { _, focused -> alpha = if (focused) 1f else 0.7f }
            setOnClickListener { openWebLogin() }
        }
        root.addView(webButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(root)
        hint.requestFocus()
        fallbackOpen = savedInstanceState?.getBoolean("webLoginOpen") == true
        fallbackNeedsCleanup = savedInstanceState?.getBoolean("webLoginNeedsCleanup") == true
        if (!fallbackOpen) restart()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("webLoginOpen", fallbackOpen)
        outState.putBoolean("webLoginNeedsCleanup", fallbackNeedsCleanup)
        super.onSaveInstanceState(outState)
    }

    private fun restart() {
        if (done || fallbackOpen) return
        job?.cancel()
        rounds = 0
        hint.text = "按 OK 刷新二维码 · 按返回键退出"
        job = lifecycleScope.launch {
            while (++rounds <= 5) {
                try {
                    runOnce()
                    return@launch
                } catch (_: KuaishouQrExpiredException) {
                    qrImage.isVisible = false
                    status.text = if (rounds < 5) "二维码已过期，正在自动刷新…" else "二维码多次过期，按 OK 重试"
                    if (rounds < 5) delay(800)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.w("KuaishouLogin", "login failed type=${error.javaClass.simpleName}")
                    qrImage.isVisible = false
                    status.text = "登录未完成：${error.message ?: "网络异常"}"
                    hint.text = "按 OK 重试"
                    return@launch
                }
            }
        }
    }

    private suspend fun runOnce() {
        qrImage.visibility = View.INVISIBLE
        status.text = "正在获取二维码…"
        val qr = login.startQr()
        val bitmap = BitmapFactory.decodeByteArray(qr.pngBytes, 0, qr.pngBytes.size)
            ?: throw java.io.IOException("二维码解码失败")
        qrImage.setImageBitmap(bitmap)
        qrImage.isVisible = true
        status.text = "等待扫码…"
        val scannedUser = login.awaitScan(qr)
        status.text = "已扫码，待确认…"
        val handshake = login.exchangeSession(qr)
        qrImage.isVisible = false
        status.text = "扫码成功，正在加载…"
        if (withTimeoutOrNull(30_000L) { login.completeSso(qr, handshake, scannedUser) } == true) {
            succeed()
        } else {
            openWebLogin(startOnWww = true)
        }
    }

    private fun openWebLogin(startOnWww: Boolean = false) {
        if (done || fallbackOpen) return
        fallbackOpen = true
        fallbackNeedsCleanup = startOnWww
        job?.cancel()
        qrImage.visibility = View.INVISIBLE
        webLogin.launch(
            Intent(this, WebLoginActivity::class.java)
                .putExtra(WebLoginActivity.EXTRA_SSO_FALLBACK, startOnWww),
        )
    }

    private fun succeed() {
        done = true
        status.text = "登录成功，正在返回…"
        setResult(RESULT_OK)
        lifecycleScope.launch {
            delay(600)
            finish()
        }
    }
}
