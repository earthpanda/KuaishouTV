package com.dongpiandi.kuaishoutv.network

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.util.Log
import com.dongpiandi.kuaishoutv.model.UserProfile
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal enum class KuaishouLoginSite(val sid: String, val origin: String) {
    WEB("kuaishou.server.webday7", "https://www.kuaishou.com"),
    LIVE("kuaishou.live.web", "https://live.kuaishou.com"),
    WEB_COMPAT("kuaishou.web.cp.api", "https://www.kuaishou.com"),
}

internal data class QrSession(
    val pngBytes: ByteArray,
    val token: String,
    val signature: String,
    val expireAt: Long,
    val sid: String = KuaishouLoginSite.WEB.sid,
    val origin: String = KuaishouLoginSite.WEB.origin,
)

internal class KuaishouQrExpiredException(message: String) : IOException(message)

internal class KuaishouLogin(context: Context) {
    private val preferences = context.getSharedPreferences("kuaishou_session", Context.MODE_PRIVATE)
    private val cookies by lazy { CookieManager.getInstance() }
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            val cookie = cookies.getCookie(url)
            val response = chain.proceed(
                if (cookie.isNullOrBlank()) request else request.newBuilder().header("Cookie", cookie).build(),
            )
            response.headers("Set-Cookie").forEach { cookies.setCookie(url, it) }
            response
        }
        .build()

    suspend fun startQr(site: KuaishouLoginSite = KuaishouLoginSite.WEB): QrSession {
        val sid = if (site == KuaishouLoginSite.WEB) {
            post(
                site.origin + "/rest/v/system/startup",
                site.origin,
                "{}".toRequestBody("application/json".toMediaType()),
                mapOf("kpn" to "KUAISHOU_VISION", "kpf" to "PC_WEB"),
            ).field("sid")?.takeIf(String::isNotBlank) ?: site.sid
        } else {
            site.sid
        }
        val result = post("$QR_BASE/start", site.origin, form("sid" to sid))
        val expiry = result.required("expireTime").toLong()
        val image = result.required("imageData").substringAfter(',').filterNot(Char::isWhitespace)
        val png = Base64.getDecoder().decode(image)
        require(png.take(8) == listOf<Byte>(-119, 80, 78, 71, 13, 10, 26, 10)) { "快手二维码不是 PNG" }
        return QrSession(
            png, result.required("qrLoginToken"), result.required("qrLoginSignature"),
            if (expiry < 100_000_000_000L) expiry * 1000 else expiry, sid, site.origin,
        )
    }

    /**
     * 等待手机扫码。只有响应里带 user 才算真的扫了；
     * 空响应/无 user 的 result=1 一律当作还在等，持续轮询到二维码过期。
     */
    suspend fun awaitScan(qr: QrSession): JsonObject {
        var loggedWaiting = false
        while (true) {
            val remaining = qr.expireAt - System.currentTimeMillis()
            if (remaining <= 0) throw KuaishouQrExpiredException("登录二维码已过期，请重新出图")
            val answer = try {
                post("$QR_BASE/scanResult", qr.origin, qrForm(qr), timeoutMs = minOf(remaining, 12_000L))
            } catch (error: RetryableLoginException) {
                null
            }
            val user = answer?.get("user")
            if (user is JsonObject) {
                Log.i(TAG, "scanResult result=1 userObject=true fields=${user.keys}")
                return user
            }
            if (!loggedWaiting) {
                Log.i(TAG, "scanResult waiting (timeout, empty body or no user object)")
                loggedWaiting = true
            }
            delay(800L)
        }
    }

    suspend fun exchangeSession(qr: QrSession): JsonObject {
        val accepted = awaitQrResult(
            "$QR_BASE/acceptResult", qr,
            form("qrLoginToken" to qr.token, "qrLoginSignature" to qr.signature, "sid" to qr.sid),
        )
        Log.i(TAG, "acceptResult result=1 qrToken=true")
        val result = post(
            "$IDENTITY/pass/kuaishou/login/qr/callback", qr.origin,
            form("qrToken" to accepted.required("qrToken"), "sid" to qr.sid),
        )
        Log.i(TAG, "callback result=1 identityCookies=${KuaishouSession.cookiesAt(IDENTITY).keys} wwwCookies=${KuaishouSession.wwwCookies().keys}")
        return result
    }

    suspend fun completeSso(qr: QrSession, handshake: JsonObject, user: JsonObject): Boolean {
        val pass = ssoGet("$IDENTITY/pass/kuaishou/login/passToken", qr)
        val token = pass?.accessToken(qr.sid) ?: handshake.accessToken(qr.sid)
        if ("${qr.sid}_st" !in KuaishouSession.wwwCookies()) {
            ssoGet("${KUAISHOU_ORIGIN}rest/infra/sts", qr, token)
        }
        val signedIn = KuaishouSession.hasWwwLogin(qr.sid)
        Log.i(TAG, "sso wwwLogin=$signedIn wwwCookies=${KuaishouSession.wwwCookies().keys}")
        if (signedIn) saveProfile(user)
        return signedIn
    }

    private fun JsonObject.accessToken(sid: String) =
        listOf("$sid.at", "${sid}_at", "authToken").firstNotNullOfOrNull { name ->
            field(name)?.takeIf(String::isNotBlank)
        }

    private suspend fun ssoGet(endpoint: String, qr: QrSession, token: String? = null): JsonObject? {
        val url = endpoint.toHttpUrl().newBuilder().addQueryParameter("sid", qr.sid).apply {
            if (token != null) addQueryParameter("authToken", token)
        }.build()
        val request = Request.Builder().url(url)
            .header("User-Agent", KUAISHOU_UA)
            .header("Referer", "${qr.origin.trimEnd('/')}/")
            .header("Accept", "application/json,text/html,*/*")
            .build()
        val step = url.pathSegments.last()
        return try {
            execute(request, 10_000L) { response ->
                val body = response.body?.string().orEmpty()
                val json = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                Log.i(TAG, "$step HTTP=${response.code} result=${json?.field("result")} authToken=${json?.accessToken(qr.sid) != null} host=${response.request.url.host}")
                json?.takeIf { response.isSuccessful && it.field("result") == "1" }
            }
        } catch (error: IOException) {
            Log.w(TAG, "$step request failed type=${error.javaClass.simpleName}")
            null
        }
    }

    fun hasSession(): Boolean = KuaishouSession.hasWwwLogin() || KuaishouSession.hasLiveLogin()

    suspend fun verifySession(): Boolean {
        val expectedUid = KuaishouSession.cookiesAt("${KuaishouLoginSite.LIVE.origin}/")["userId"]
        val profile = fetchLiveProfile(expectedUid)
        val verified = listOf("uid", "nickname", "avatar").all { !profile[it].isNullOrBlank() }
        Log.i(TAG, "ASSERT wwwLogin=${KuaishouSession.hasWwwLogin()} feed=false profile=$verified")
        return verified
    }

    suspend fun clear() {
        suspendCancellableCoroutine<Unit> { continuation ->
            cookies.removeAllCookies { if (continuation.isActive) continuation.resume(Unit) }
        }
        WebStorage.getInstance().deleteAllData()
        withContext(Dispatchers.IO) {
            cookies.flush()
            check(preferences.edit().clear().commit()) { "快手账号资料清除失败" }
        }
        Log.i(TAG, "logout wwwLogin=${KuaishouSession.hasWwwLogin()} feed=false profile=false")
    }

    private suspend fun saveProfile(user: JsonObject) = withContext(Dispatchers.IO) {
        val values = profileFields(user)
        val editor = preferences.edit().clear()
        values.forEach { (key, value) -> editor.putString(key, value) }
        cookies.flush()
        check(editor.commit()) { "快手账号资料保存失败" }
    }

    suspend fun profile(feed: KuaishouFeed): UserProfile {
        if (!hasSession()) throw ContentSessionExpiredException()
        val webUserId = KuaishouSession.wwwCookies()["userId"]
        val liveUserId = KuaishouSession.cookiesAt("${KuaishouLoginSite.LIVE.origin}/")["userId"]
        val liveProfile = fetchLiveProfile(liveUserId)
        val directProfile = if ("uid" in liveProfile || !KuaishouSession.hasWwwLogin()) {
            liveProfile
        } else {
            fetchWwwProfile()
        }
        val verifiedUid = directProfile["uid"] ?: throw ContentSessionExpiredException()
        val publicProfile = if (directProfile["nickname"] == null || directProfile["avatar"] == null) {
            try {
                feed.publicProfile(webUserId ?: verifiedUid)?.let(::profileFields).orEmpty()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "visionProfile failed type=${error.javaClass.simpleName}")
                emptyMap()
            }
        } else emptyMap()
        val cachedUid = preferences.getString("uid", null)
        val cacheMatches = cachedUid != null && (cachedUid == verifiedUid || cachedUid == (webUserId ?: liveUserId))
        fun field(key: String) = directProfile[key] ?: publicProfile[key] ?:
            if (cacheMatches) preferences.getString(key, null) else null
        return UserProfile(
            nickname = field("nickname").orEmpty(), uniqueId = field("number") ?: verifiedUid, secUid = verifiedUid,
            avatarUrl = field("avatar"), followerCount = 0, followingCount = 0, totalFavorited = 0,
            likingCount = 0, signature = "", uid = verifiedUid,
        )
    }

    private suspend fun fetchWwwProfile(): Map<String, String> {
        val request = Request.Builder().url("${KUAISHOU_ORIGIN}rest/v/profile/get")
            .header("User-Agent", KUAISHOU_UA)
            .header("Referer", KUAISHOU_ORIGIN)
            .header("Content-Type", "application/json")
            .build()
        return try {
            execute(request, 6_000L) { response ->
                val json = if (response.isSuccessful) {
                    runCatching { Json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject }.getOrNull()
                } else null
                val data = json?.get("data") as? JsonObject ?: json
                val values = data?.takeIf { json?.field("result") == "1" }?.let(::profileFields).orEmpty()
                Log.i(TAG, "www profile fallback HTTP=${response.code} result=${json?.field("result")} fields=${values.keys}")
                values
            }
        } catch (error: IOException) {
            Log.w(TAG, "www profile fallback failed type=${error.javaClass.simpleName}")
            emptyMap()
        }
    }

    private suspend fun fetchLiveProfile(expectedUserId: String?): Map<String, String> {
        val origin = KuaishouLoginSite.LIVE.origin
        if (!KuaishouSession.hasLiveLogin()) return emptyMap()
        val request = Request.Builder().url("$origin/live_api/baseuser/userinfo")
            .header("User-Agent", KUAISHOU_UA)
            .header("Referer", "$origin/")
            .header("Origin", origin)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            execute(request, 4_000L) { response ->
                val json = if (response.isSuccessful) {
                    runCatching { Json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject }.getOrNull()
                } else null
                val owner = (json?.get("data") as? JsonObject)?.get("ownerInfo") as? JsonObject
                val fields = owner?.let(::profileFields).orEmpty()
                val verified = fields["uid"]?.let { expectedUserId == null || it == expectedUserId } == true
                val values = if (verified) fields else emptyMap()
                Log.i(TAG, "live profile HTTP=${response.code} wwwLogin=${KuaishouSession.hasWwwLogin()} profile=$verified ownerFields=${values.keys}")
                values
            }
        } catch (error: IOException) {
            Log.w(TAG, "live profile request failed type=${error.javaClass.simpleName}")
            emptyMap()
        }
    }

    private fun profileFields(user: JsonObject): Map<String, String> = buildMap {
        fun first(vararg names: String) = names.firstNotNullOfOrNull { user.field(it)?.takeIf(String::isNotBlank) }
        first("userId", "user_id", "id", "uid")?.let { put("uid", it) }
        first("userDefineId", "kwaiId", "kuaishouId", "eid")?.let { put("number", it) }
        first("userName", "user_name", "nickname", "name", "userNickName")?.let { put("nickname", it) }
        first("headUrl", "headurl", "headerUrl", "avatar", "avatarUrl", "headImgUrl", "userHead")
            ?.takeIf { it.startsWith("https://") }?.let { put("avatar", it) }
    }

    private suspend fun awaitQrResult(url: String, qr: QrSession, body: FormBody): JsonObject {
        while (true) {
            val remaining = qr.expireAt - System.currentTimeMillis()
            if (remaining <= 0) throw KuaishouQrExpiredException("登录二维码已过期，请重新出图")
            try {
                return post(url, qr.origin, body, timeoutMs = minOf(remaining, 45_000L))
            } catch (error: RetryableLoginException) {
                delay(minOf(1_000L, remaining))
            }
        }
    }

    private suspend fun post(
        url: String,
        origin: String,
        body: RequestBody,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 20_000L,
    ): JsonObject {
        val builder = Request.Builder().url(url).post(body)
            .header("User-Agent", KUAISHOU_UA)
            .header("Origin", origin)
            .header("Referer", "$origin/")
        headers.forEach { (name, value) -> builder.header(name, value) }
        return execute(builder.build(), timeoutMs, ::parseResponse)
    }

    private suspend fun <T> execute(request: Request, timeoutMs: Long, parse: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(RetryableLoginException("快手登录请求超时或连接失败", e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = response.use {
                        if (!continuation.isActive) return
                        runCatching { parse(it) }
                    }
                    continuation.resumeWith(result)
                }
            })
        }

    private fun parseResponse(response: Response): JsonObject {
        val status = response.code
        if (status == 408 || status == 429 || status >= 500) {
            throw RetryableLoginException("快手登录服务暂不可用（HTTP $status）")
        }
        if (!response.isSuccessful) throw IOException("快手登录请求失败（HTTP $status）")
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) throw RetryableLoginException("快手登录返回空响应")
        val result = Json.parseToJsonElement(body) as? JsonObject
            ?: throw IOException("快手登录返回格式异常")
        val code = result.field("result")?.toIntOrNull()
        if (code != 1 || response.request.url.pathSegments.last() != "scanResult") {
            Log.i(TAG, "${response.request.url.pathSegments.last()} HTTP=$status result=$code")
        }
        when (code) {
            1 -> return result
            707 -> throw KuaishouQrExpiredException("登录二维码已过期，请重新出图")
            100110020 -> throw KuaishouQrExpiredException("扫码票据失效，请重新扫码")
            else -> throw IOException("快手登录失败（$code）${result.field("error_msg").orEmpty()}")
        }
    }

    private fun qrForm(qr: QrSession) = form("qrLoginToken" to qr.token, "qrLoginSignature" to qr.signature)

    private fun form(vararg fields: Pair<String, String>) =
        FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()

    private fun JsonObject.field(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.required(name: String) =
        field(name)?.takeIf(String::isNotBlank) ?: throw IOException("快手登录响应缺少 $name")

    private class RetryableLoginException(message: String, cause: IOException? = null) : IOException(message, cause)

    private companion object {
        const val TAG = "KuaishouLogin"
        const val IDENTITY = "https://id.kuaishou.com"
        const val QR_BASE = "$IDENTITY/rest/c/infra/ks/qr"
    }
}
