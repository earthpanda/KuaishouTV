package com.dongpiandi.kuaishoutv

import android.graphics.drawable.Drawable
import android.util.Log
import android.widget.ImageView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.dongpiandi.kuaishoutv.network.KUAISHOU_ORIGIN
import com.dongpiandi.kuaishoutv.network.KUAISHOU_UA
import com.dongpiandi.kuaishoutv.network.profileAvatarUrl
import java.io.IOException
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal object AccountAvatarLoader {
    private const val placeholder = R.drawable.lantern_account_avatar_placeholder
    private const val maxBytes = 4L * 1024 * 1024
    private val client = OkHttpClient.Builder().callTimeout(6, TimeUnit.SECONDS)
        .followSslRedirects(false).retryOnConnectionFailure(false).build()
    private data class Load(val url: String, var job: Job? = null, var displayed: Boolean = false)
    private val loads = WeakHashMap<ImageView, Load>()

    fun load(view: ImageView, rawUrl: String?) {
        val url = profileAvatarUrl(rawUrl, KUAISHOU_ORIGIN)
        if (url != null && loads[view]?.let { it.url == url && (it.displayed || it.job?.isActive == true) } == true) return
        loads.remove(view)?.job?.cancel()
        val glide = Glide.with(view)
        glide.clear(view)
        view.setImageResource(placeholder)
        if (url == null) return
        val scope = view.findViewTreeLifecycleOwner()?.lifecycleScope ?: return
        val load = Load(url)
        loads[view] = load
        val request = Request.Builder().url(url)
            .header("User-Agent", KUAISHOU_UA).header("Referer", KUAISHOU_ORIGIN)
            .header("Accept", "image/*").build()
        // Keep CDN query parameters in the request and out of logcat.
        val logUrl = url.toHttpUrl().newBuilder().query(null).fragment(null).build()
        load.job = scope.launch {
            var status: Int? = null
            try {
                val image = download(request)
                status = image.code
                if (loads[view] !== load) return@launch
                glide.load(image.bytes).error(placeholder).circleCrop().dontAnimate()
                    .listener(object : RequestListener<Drawable> {
                        override fun onLoadFailed(e: GlideException?, model: Any?, target: Target<Drawable>, isFirstResource: Boolean): Boolean {
                            val error = e?.rootCauses?.firstOrNull() ?: e
                            Log.w("KuaishouLogin", "avatar url=$logUrl http=${image.code} error=${error?.javaClass?.simpleName ?: "decode"}")
                            return false
                        }

                        override fun onResourceReady(resource: Drawable, model: Any, target: Target<Drawable>, dataSource: DataSource,
                            isFirstResource: Boolean): Boolean {
                            load.displayed = true
                            Log.i("KuaishouLogin", "avatar url=$logUrl http=${image.code}")
                            return false
                        }
                    }).into(view)
            } catch (error: IOException) {
                val code = (error as? AvatarResponseException)?.code ?: status
                Log.w("KuaishouLogin", "avatar url=$logUrl http=${code ?: "unavailable"} error=${(error.cause ?: error).javaClass.simpleName}")
            } catch (error: RuntimeException) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Log.w("KuaishouLogin", "avatar url=$logUrl http=${status ?: "unavailable"} error=${error.javaClass.simpleName}")
            }
        }
    }

    private data class AvatarImage(val code: Int, val bytes: ByteArray)
    private class AvatarResponseException(val code: Int, cause: IOException? = null) : IOException("Avatar HTTP $code", cause)

    private suspend fun download(request: Request): AvatarImage = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!continuation.isActive) return
                    val result = runCatching {
                        if (!it.isSuccessful) throw AvatarResponseException(it.code)
                        try {
                            val source = it.body?.source() ?: throw IOException("Empty avatar")
                            if (source.request(maxBytes + 1)) throw IOException("Avatar exceeds size limit")
                            AvatarImage(it.code, source.readByteArray())
                        } catch (error: IOException) {
                            throw AvatarResponseException(it.code, error)
                        }
                    }
                    continuation.resumeWith(result)
                }
            }
        })
    }
}
